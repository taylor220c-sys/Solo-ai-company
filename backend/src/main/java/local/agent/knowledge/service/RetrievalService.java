package local.agent.knowledge.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.stream.Collectors;

import local.agent.knowledge.api.KnowledgeException;
import local.agent.knowledge.api.KnowledgeGateway;
import local.agent.knowledge.entity.KnowledgeBase;
import local.agent.knowledge.repository.KnowledgeChunkRepository;
import local.agent.knowledge.repository.KnowledgeDocumentRepository;
import local.agent.knowledge.repository.QueryCancellation;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication
class RetrievalService implements KnowledgeGateway {
    private final KnowledgeService service;
    private final KnowledgeDocumentRepository documents;
    private final KnowledgeChunkRepository chunks;
    private final EmbeddingService embeddings;
    private final KnowledgeSettings settings;
    private final TransactionTemplate transaction;
    private final QueryCancellation cancellation;

    RetrievalService(KnowledgeService service, KnowledgeDocumentRepository documents, KnowledgeChunkRepository chunks,
            EmbeddingService embeddings, KnowledgeSettings settings, TransactionTemplate transaction,
            QueryCancellation cancellation) {
        this.service = service;
        this.documents = documents;
        this.chunks = chunks;
        this.embeddings = embeddings;
        this.settings = settings;
        this.transaction = transaction;
        this.cancellation = cancellation;
    }

    private KnowledgeBase target(UUID id, UUID spaceId) {
        service.authorize(false);
        var base = service.find(id);
        if (!base.spaceId().equals(spaceId)) throw new KnowledgeException(7005);
        if (!base.ready()) throw new KnowledgeException(7007);
        embeddings.check(base.embeddingModelId());
        return base;
    }

    @Override
    public void check(UUID id, UUID spaceId) {
        target(id, spaceId);
    }

    @Override
    public void verify(UUID id, UUID spaceId, Result result) {
        var base = target(id, spaceId);
        if (base.version() != result.version()) throw new KnowledgeException(7005);
        var ids = result.hits().stream().map(Hit::documentId).collect(Collectors.toSet());
        if (ids.isEmpty()) throw new KnowledgeException(7008);
        if (documents.countByBaseIdAndStateAndIdIn(id, "READY", ids) != ids.size()) {
            throw new KnowledgeException(7005);
        }
    }

    @Override
    public Search prepareSearch(UUID id, UUID spaceId, String question, Duration remaining) {
        return new Search() {
            final long deadline = System.nanoTime() + remaining.toNanos();
            boolean started;
            volatile boolean cancelled;
            volatile ModelGateway.EmbeddingCall call;
            Runnable stopQuery;

            @Override
            public void cancel() {
                cancelled = true;
                var active = call;
                if (active != null) active.cancel();
                synchronized (this) {
                    if (stopQuery != null) {
                        try {
                            stopQuery.run();
                        } catch (RuntimeException alreadyFinished) {
                            // The transaction-local timeout remains in force.
                        }
                    }
                }
            }

            Duration budget() {
                if (cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException();
                long nanos = deadline - System.nanoTime();
                if (nanos < 1_000_000) throw new KnowledgeException(7012);
                return Duration.ofNanos(nanos);
            }

            @Override
            public Result execute() {
                synchronized (this) {
                    if (started) throw new IllegalStateException("Search already started");
                    started = true;
                }
                budget();
                var base = target(id, spaceId);
                if (base.dimension() == null || !documents.existsByBaseIdAndState(id, "READY")) {
                    throw new KnowledgeException(7008);
                }
                ModelGateway.Vectors result;
                try {
                    call = embeddings.models.prepareEmbedding(base.embeddingModelId(), List.of(question), budget());
                    budget();
                    result = call.execute();
                } catch (ModelException e) {
                    throw EmbeddingService.translate(e);
                } finally {
                    call = null;
                }
                budget();
                if (EmbeddingService.dimension(result.values(), 1) != base.dimension()) {
                    throw new KnowledgeException(7011);
                }
                String vector = EmbeddingService.parameter(result.values().getFirst());
                List<Hit> hits;
                try {
                    hits = transaction.execute(tx -> {
                        chunks.limitQuery(budget().toMillis());
                        synchronized (this) {
                            budget();
                            stopQuery = cancellation.current();
                        }
                        try {
                            budget();
                            return chunks.search(id, spaceId, base.embeddingModelId(), base.version(),
                                    base.dimension(), vector, settings.minScore(), settings.topK()).stream()
                                    .map(r -> new Hit(r.getDocumentId(), r.getChunkId(), r.getFileName(),
                                            r.getOrdinal(), r.getContent())).toList();
                        } finally {
                            synchronized (this) { stopQuery = null; }
                        }
                    });
                } catch (DataAccessException e) {
                    budget();
                    throw new KnowledgeException(1099);
                }
                budget();
                if (hits.isEmpty()) {
                    if (target(id, spaceId).version() != base.version()) throw new KnowledgeException(7005);
                    throw new KnowledgeException(7008);
                }
                return new Result(base.version(), hits);
            }
        };
    }
}
