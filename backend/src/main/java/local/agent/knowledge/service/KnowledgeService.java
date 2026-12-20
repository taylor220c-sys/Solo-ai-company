package local.agent.knowledge.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import local.agent.knowledge.api.KnowledgeException;
import local.agent.knowledge.entity.KnowledgeBase;
import local.agent.knowledge.entity.KnowledgeDocument;
import local.agent.knowledge.entity.KnowledgeTask;
import local.agent.knowledge.repository.KnowledgeBaseRepository;
import local.agent.knowledge.repository.KnowledgeDocumentRepository;
import local.agent.knowledge.repository.KnowledgeTaskRepository;
import local.agent.platform.api.CurrentUser;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication
public class KnowledgeService {
    private final CurrentUser current;
    private final KnowledgeBaseRepository bases;
    private final KnowledgeDocumentRepository documents;
    private final KnowledgeTaskRepository tasks;
    private final EmbeddingService embeddings;
    private final TransactionTemplate transaction;

    KnowledgeService(CurrentUser current, KnowledgeBaseRepository bases, KnowledgeDocumentRepository documents,
            KnowledgeTaskRepository tasks, EmbeddingService embeddings, TransactionTemplate transaction) {
        this.current = current;
        this.bases = bases;
        this.documents = documents;
        this.tasks = tasks;
        this.embeddings = embeddings;
        this.transaction = transaction;
    }

    public record PageResult<T>(List<T> list, long total, int page, int pageSize) {}
    public record Base(UUID id, String name, UUID embeddingModelId, UUID spaceId, Integer dimension,
            String metric, boolean enabled, String state, long version, Instant createdAt) {
        Base(KnowledgeBase b) {
            this(b.id(), b.name(), b.embeddingModelId(), b.spaceId(), b.dimension(), b.metric(),
                    b.enabled(), b.state(), b.version(), b.createdAt());
        }
    }
    public record Document(UUID id, UUID baseId, String fileName, Long byteCount, String state, Instant createdAt) {
        Document(KnowledgeDocument d) {
            this(d.id(), d.baseId(), d.fileName(), d.byteCount(), d.state(), d.createdAt());
        }
    }
    public record Task(UUID id, UUID baseId, UUID documentId, String kind, String status, int documentCount,
            int chunkCount, Long inputTokens, Integer errorCode, boolean remoteUnknown, Instant createdAt,
            Instant startedAt, Instant finishedAt, Long durationMs) {
        Task(KnowledgeTask t) {
            this(t.id(), t.baseId(), t.documentId(), t.kind(), t.status(), t.documentCount(), t.chunkCount(),
                    t.inputTokens(), t.errorCode(), t.remoteUnknown(), t.createdAt(), t.startedAt(),
                    t.finishedAt(), t.durationMs());
        }
    }
    public record TaskPage(List<Task> list, UUID nextCursor, boolean hasMore) {}

    UUID authorize(boolean admin) {
        var actor = current.active().orElseThrow(() -> new KnowledgeException(1002));
        if (actor.mustChangePassword()) throw new KnowledgeException(1005);
        if (admin && !"ADMIN".equals(actor.role())) throw new KnowledgeException(1004);
        return actor.id();
    }

    private static PageRequest page(int number, int size) {
        if (number < 1 || size < 1 || size > 100 || (long) (number - 1) * size > Integer.MAX_VALUE) {
            throw new KnowledgeException(7000);
        }
        return PageRequest.of(number - 1, size);
    }

    public PageResult<Base> list(int number, int size) {
        authorize(true);
        var data = bases.findAllByOrderByCreatedAtDescIdDesc(page(number, size));
        return new PageResult<>(data.map(Base::new).getContent(), data.getTotalElements(), number, size);
    }

    public PageResult<Document> documents(UUID id, int number, int size) {
        authorize(true);
        find(id);
        var data = documents.findByBaseIdAndStateNotOrderByCreatedAtDescIdDesc(id, "DELETED", page(number, size));
        return new PageResult<>(data.map(Document::new).getContent(), data.getTotalElements(), number, size);
    }

    public TaskPage tasks(UUID id, UUID cursor, int limit) {
        var owner = authorize(true);
        find(id);
        if (limit < 1 || limit > 100) throw new KnowledgeException(7000);
        var page = PageRequest.of(0, limit + 1);
        List<KnowledgeTask> rows;
        if (cursor == null) {
            rows = tasks.findByBaseIdAndOwnerIdOrderByCreatedAtDescIdDesc(id, owner, page);
        } else {
            var last = tasks.findByIdAndBaseIdAndOwnerId(cursor, id, owner)
                    .orElseThrow(() -> new KnowledgeException(7000));
            rows = tasks.recent(id, owner, last.createdAt(), cursor, page);
        }
        boolean more = rows.size() > limit;
        return new TaskPage(rows.stream().limit(limit).map(Task::new).toList(),
                more ? rows.get(limit - 1).id() : null, more);
    }

    public Base create(String name, UUID modelId) {
        authorize(true);
        String clean = name.strip();
        if (clean.isEmpty() || clean.codePointCount(0, clean.length()) > 64
                || clean.codePoints().anyMatch(c -> Character.isISOControl(c) || c >= 0xd800 && c <= 0xdfff)) {
            throw new KnowledgeException(7000);
        }
        embeddings.check(modelId);
        return transaction.execute(tx -> {
            UUID id = UUID.randomUUID();
            if (bases.create(id, clean, modelId, UUID.randomUUID()) != 1) throw new KnowledgeException(7004);
            return new Base(find(id));
        });
    }

    public Base status(UUID id, long version, boolean enabled) {
        authorize(true);
        if (enabled) embeddings.check(find(id).embeddingModelId());
        return transaction.execute(tx -> {
            var base = lockForWrite(id, version);
            base.enable(enabled);
            return new Base(base);
        });
    }

    public void remove(UUID id, UUID documentId, long version) {
        authorize(true);
        transaction.executeWithoutResult(tx -> {
            lockForWrite(id, version);
            document(id, documentId).remove();
        });
    }

    KnowledgeBase find(UUID id) {
        return bases.findById(id).orElseThrow(() -> new KnowledgeException(7003));
    }

    KnowledgeDocument document(UUID id, UUID documentId) {
        return documents.findByBaseIdAndIdAndStateNot(id, documentId, "DELETED")
                .orElseThrow(() -> new KnowledgeException(7003));
    }

    KnowledgeBase lockForWrite(UUID id, long version) {
        var base = bases.lock(id).orElseThrow(() -> new KnowledgeException(7003));
        if (tasks.active(id) != 0) throw new KnowledgeException(7006);
        if (base.version() != version) throw new KnowledgeException(7005);
        base.bump();
        return base;
    }
}
