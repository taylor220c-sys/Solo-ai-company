package local.agent.knowledge.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

@Entity
public class KnowledgeTask {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    @Column(updatable = false)
    private UUID baseId;
    @Column(updatable = false)
    private UUID documentId;
    @Column(updatable = false)
    private UUID ownerId;
    @Column(updatable = false)
    private String kind;
    private String status;
    @Column(updatable = false)
    private UUID spaceId;
    @Column(updatable = false)
    private UUID embeddingModelId;
    @Column(updatable = false)
    private int splitChars;
    private int documentCount;
    private int chunkCount;
    private Instant startedAt;
    private Instant finishedAt;
    private Long durationMs;
    private Long inputTokens;
    private Integer errorCode;
    private boolean remoteUnknown;
    @Column(updatable = false)
    private Instant createdAt;

    protected KnowledgeTask() {}

    public UUID id() { return id; }
    public UUID baseId() { return baseId; }
    public UUID documentId() { return documentId; }
    public UUID ownerId() { return ownerId; }
    public String kind() { return kind; }
    public String status() { return status; }
    public UUID spaceId() { return spaceId; }
    public UUID embeddingModelId() { return embeddingModelId; }
    public int splitChars() { return splitChars; }
    public int documentCount() { return documentCount; }
    public int chunkCount() { return chunkCount; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }
    public Long durationMs() { return durationMs; }
    public Long inputTokens() { return inputTokens; }
    public Integer errorCode() { return errorCode; }
    public boolean remoteUnknown() { return remoteUnknown; }
    public Instant createdAt() { return createdAt; }

    public KnowledgeTask(KnowledgeBase base, KnowledgeDocument document, UUID owner, int split) {
        baseId = base.id();
        ownerId = owner;
        spaceId = base.spaceId();
        embeddingModelId = base.embeddingModelId();
        splitChars = split;
        documentId = document == null ? null : document.id();
        kind = document == null ? "REBUILD" : "IMPORT";
        status = document != null && document.byteCount() == null ? "UPLOADING" : "QUEUED";
        createdAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public boolean rebuild() { return documentId == null; }
    public void queued() { status = "QUEUED"; }
    public void start() {
        startedAt = Instant.now();
        status = "RUNNING";
    }

    public void progress(int count, boolean endOfDocument, Long tokens) {
        if (chunkCount == 0) inputTokens = tokens;
        else if (tokens == null) inputTokens = null;
        else if (inputTokens != null) inputTokens = Math.addExact(inputTokens, tokens);
        chunkCount = Math.addExact(chunkCount, count);
        if (endOfDocument) documentCount++;
    }

    public void finish(Integer error, boolean unknown, boolean usageIncomplete) {
        finishedAt = Instant.now();
        durationMs = Math.max(0L, java.time.Duration.between(createdAt, finishedAt).toMillis());
        errorCode = error;
        remoteUnknown = unknown;
        if (usageIncomplete) inputTokens = null;
        status = error == null ? "SUCCEEDED" : error == 7012 ? "TIMED_OUT" : "FAILED";
    }
}
