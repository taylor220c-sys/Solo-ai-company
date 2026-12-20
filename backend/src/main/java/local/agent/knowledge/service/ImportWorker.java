package local.agent.knowledge.service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import jakarta.annotation.PostConstruct;
import local.agent.knowledge.api.KnowledgeException;
import local.agent.knowledge.entity.KnowledgeBase;
import local.agent.knowledge.entity.KnowledgeDocument;
import local.agent.knowledge.entity.KnowledgeTask;
import local.agent.knowledge.repository.KnowledgeBaseRepository;
import local.agent.knowledge.repository.KnowledgeChunkRepository;
import local.agent.knowledge.repository.KnowledgeDocumentRepository;
import local.agent.knowledge.repository.KnowledgeTaskRepository;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import local.agent.platform.api.FileStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@ConditionalOnWebApplication
class ImportWorker {
    private static final Logger log = LoggerFactory.getLogger(ImportWorker.class);
    private final KnowledgeService service;
    private final KnowledgeBaseRepository bases;
    private final KnowledgeDocumentRepository documents;
    private final KnowledgeTaskRepository tasks;
    private final KnowledgeChunkRepository chunks;
    private final EmbeddingService embeddings;
    private final KnowledgeSettings settings;
    private final FileStorage files;
    private final JsonMapper json;
    private final TransactionTemplate transaction;

    ImportWorker(KnowledgeService service, KnowledgeBaseRepository bases, KnowledgeDocumentRepository documents,
            KnowledgeTaskRepository tasks, KnowledgeChunkRepository chunks, EmbeddingService embeddings,
            KnowledgeSettings settings, FileStorage files, JsonMapper json, TransactionTemplate transaction) {
        this.service = service;
        this.bases = bases;
        this.documents = documents;
        this.tasks = tasks;
        this.chunks = chunks;
        this.embeddings = embeddings;
        this.settings = settings;
        this.files = files;
        this.json = json;
        this.transaction = transaction;
    }

    @PostConstruct
    void recover() {
        transaction.executeWithoutResult(tx -> {
            bases.interruptWrites();
            documents.interruptWrites();
            tasks.interruptWrites(Instant.now());
        });
    }

    private record Write(KnowledgeBase base, KnowledgeTask task) {}

    private Write locked(KnowledgeTask expected, String status) {
        var base = bases.lock(expected.baseId()).orElseThrow();
        var task = tasks.findById(expected.id()).orElseThrow();
        if (!base.id().equals(task.baseId()) || !base.spaceId().equals(task.spaceId())
                || !base.embeddingModelId().equals(task.embeddingModelId())
                || !task.spaceId().equals(expected.spaceId()) || !task.status().equals(status)
                || !(task.rebuild() ? base.state().equals("REBUILDING") : base.ready())) {
            throw new KnowledgeException(7005);
        }
        return new Write(base, task);
    }

    KnowledgeTask uploaded(KnowledgeTask expected, long bytes) {
        return transaction.execute(tx -> {
            var task = locked(expected, "UPLOADING").task();
            service.document(task.baseId(), task.documentId()).uploaded(bytes);
            task.queued();
            return task;
        });
    }

    // A provider can charge for a response even if its vectors cannot be published.
    static final class Usage {
        private Long total;
        private boolean missing;

        void add(Long tokens) {
            if (tokens == null) missing = true;
            else total = Math.addExact(total == null ? 0L : total, tokens);
        }

        Long total() { return missing ? null : total; }
    }

    void run(UUID id, long deadline) {
        KnowledgeTask task;
        var usage = new Usage();
        try {
            task = tasks.findById(id).orElseThrow();
            awaitCapacity(task, deadline);
            transaction.executeWithoutResult(tx -> {
                var write = locked(task, "QUEUED");
                remaining(deadline);
                write.task().start();
            });
            if (task.rebuild()) {
                var page = PageRequest.of(0, settings.batchSize());
                var batch = documents.findByBaseIdAndStateOrderById(task.baseId(), "READY", page);
                while (!batch.isEmpty()) {
                    for (var doc : batch) process(task, doc, deadline, usage);
                    batch = documents.published(task.baseId(), batch.getLast().id(), page);
                }
            } else {
                process(task, service.document(task.baseId(), task.documentId()), deadline, usage);
            }
            authorize(task);
            embeddings.check(task.embeddingModelId());
            remaining(deadline);
            transaction.executeWithoutResult(tx -> {
                var write = locked(task, "RUNNING");
                remaining(deadline);
                finish(write, null, false, usage.total());
            });
        } catch (RuntimeException e) {
            int code = switch (e) {
                case KnowledgeException problem -> problem.code();
                case CancellationException cancelled -> 7013;
                default -> 1099;
            };
            boolean unknown = code == 2012 || code == 2013 || code == 7013;
            if (code == 1002 || code == 1004 || code == 1005) code = 7014;
            if (code == 2012 && deadline - System.nanoTime() < 1_000_000) code = 7012;
            if (code == 1099) log.error("Import {} failed ({})", id, e.getClass().getSimpleName());
            boolean interrupted = Thread.interrupted();
            try {
                fail(id, code, unknown, unknown ? null : usage.total());
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            return;
        }
        // Cleanup never changes a successful publication into a failed import.
        try {
            while (deadline - System.nanoTime() > 0 && !Thread.currentThread().isInterrupted()) {
                int removed = transaction.execute(tx -> {
                    var base = bases.lock(task.baseId()).orElseThrow();
                    if (!base.spaceId().equals(task.spaceId()) || tasks.active(base.id()) != 0) return 0;
                    return chunks.cleanReplaced(base.id(), task.id(), base.spaceId(), task.documentId(),
                            task.rebuild(), settings.cleanupBatch());
                });
                if (removed < settings.cleanupBatch()) break;
            }
        } catch (RuntimeException e) {
            log.warn("Superseded chunks for task {} retained ({})", id, e.getClass().getSimpleName());
        }
    }

    void fail(UUID id, int code, boolean unknown, Long totalTokens) {
        // Retry only the local, conditional terminal write. Never resubmit an embedding request.
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                var expected = tasks.findById(id).orElseThrow();
                transaction.executeWithoutResult(tx -> {
                    var base = bases.lock(expected.baseId()).orElseThrow();
                    var task = tasks.findById(id).orElseThrow();
                    if (task.finishedAt() != null || !task.baseId().equals(base.id())
                            || !task.spaceId().equals(base.spaceId())) return;
                    finish(new Write(base, task), code, unknown, totalTokens);
                });
                return;
            } catch (RuntimeException e) {
                log.error("Could not finalize import {} on attempt {} ({})", id, attempt, e.getClass().getSimpleName());
            }
        }
    }

    private void finish(Write write, Integer code, boolean unknown, Long totalTokens) {
        var task = write.task();
        if (task.rebuild()) {
            write.base().finishRebuild(code == null);
        } else {
            var doc = service.document(task.baseId(), task.documentId());
            if (!doc.state().equals("PENDING") && !(code != null && doc.state().equals("UPLOADING"))) {
                throw new KnowledgeException(7005);
            }
            doc.finish(code);
        }
        task.finish(code, unknown, totalTokens);
        write.base().bump();
    }

    private void authorize(KnowledgeTask task) {
        if (!service.authorize(true).equals(task.ownerId())) throw new KnowledgeException(7014);
    }

    private static Duration remaining(long deadline) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        long nanos = deadline - System.nanoTime();
        if (nanos < 1_000_000) throw new KnowledgeException(7012);
        return Duration.ofNanos(nanos);
    }

    private void pause(long deadline) {
        Duration left = remaining(deadline);
        try {
            Thread.sleep(settings.capacityPoll().compareTo(left) < 0 ? settings.capacityPoll() : left);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }

    private ModelGateway.EmbeddingLimits awaitCapacity(KnowledgeTask task, long deadline) {
        while (true) {
            remaining(deadline);
            authorize(task);
            var limits = embeddings.check(task.embeddingModelId());
            if (limits.available()) return limits;
            pause(deadline);
        }
    }

    private record Row(int ordinal, String content, String embedding) {}

    private void process(KnowledgeTask task, KnowledgeDocument doc, long deadline, Usage usage) {
        remaining(deadline);
        List<String> parts;
        try (var input = files.open(doc.fileId())) {
            var bytes = input.readNBytes(settings.maxFileBytes() + 1);
            if (bytes.length > settings.maxFileBytes()) throw new KnowledgeException(7002);
            if (doc.byteCount() == null || bytes.length != doc.byteCount()) throw new KnowledgeException(7010);
            parts = DocumentText.split(bytes, task.splitChars(), settings.lookback(), settings.maxChunks());
        } catch (IOException e) {
            throw new KnowledgeException(7010);
        }

        for (int start = 0; start < parts.size();) {
            var limits = awaitCapacity(task, deadline);
            int end = start;
            int budget = limits.maxCharacters();
            while (end < parts.size() && end - start < Math.min(settings.batchSize(), limits.maxItems())
                    && parts.get(end).length() <= budget) {
                budget -= parts.get(end++).length();
            }
            if (end == start) throw new KnowledgeException(7001);
            var input = parts.subList(start, end);
            ModelGateway.Vectors result;
            try {
                result = embeddings.models.embed(task.embeddingModelId(), input, remaining(deadline));
            } catch (ModelException e) {
                if (e.code() != 2005) {
                    usage.add(null);
                    throw EmbeddingService.translate(e);
                }
                // The model service only returns 2005 when no attempt was dispatched.
                pause(deadline);
                continue;
            }
            usage.add(result.usage().inputTokens());
            authorize(task);
            remaining(deadline);
            int dimension = EmbeddingService.dimension(result.values(), input.size());
            var rows = new ArrayList<Row>();
            for (int i = 0; i < input.size(); i++) {
                rows.add(new Row(start + i + 1, input.get(i), EmbeddingService.parameter(result.values().get(i))));
            }
            var payload = json.writeValueAsString(rows);
            boolean last = end == parts.size();
            transaction.executeWithoutResult(tx -> {
                var write = locked(task, "RUNNING");
                var base = write.base();
                var current = service.document(base.id(), doc.id());
                if (!current.state().equals(task.rebuild() ? "READY" : "PENDING")
                        || !task.rebuild() && !current.id().equals(task.documentId())) throw new KnowledgeException(7005);
                if (base.dimension() != null && base.dimension() != dimension) throw new KnowledgeException(7011);
                base.setDimension(dimension);
                remaining(deadline);
                if (chunks.append(base.id(), doc.id(), task.id(), base.spaceId(), dimension, payload) != rows.size()) {
                    throw new IllegalStateException("Incomplete batch");
                }
                write.task().progress(rows.size(), last, usage.total());
            });
            start = end;
        }
    }
}
