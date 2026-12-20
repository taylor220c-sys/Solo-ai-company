package local.agent.knowledge.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

@Entity
public class KnowledgeDocument {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    @Column(updatable = false)
    private UUID baseId;
    @Column(updatable = false)
    private UUID fileId;
    @Column(updatable = false)
    private String fileName;
    private Long byteCount;
    private String state;
    private Instant deletedAt;
    @Column(updatable = false)
    private Instant createdAt;

    protected KnowledgeDocument() {}

    public UUID id() { return id; }
    public UUID baseId() { return baseId; }
    public UUID fileId() { return fileId; }
    public String fileName() { return fileName; }
    public Long byteCount() { return byteCount; }
    public String state() { return state; }
    public Instant createdAt() { return createdAt; }

    public KnowledgeDocument(UUID baseId, String fileName) {
        this.baseId = baseId;
        fileId = UUID.randomUUID();
        this.fileName = fileName;
        state = "UPLOADING";
        createdAt = Instant.now();
    }

    public void uploaded(long bytes) {
        byteCount = bytes;
        state = "PENDING";
    }

    public boolean canRetry() {
        return byteCount != null && (state.equals("FAILED") || state.equals("INTERRUPTED"));
    }

    public void retry() { state = "PENDING"; }
    public void finish(Integer error) {
        state = switch (error) {
            case null -> "READY";
            case 7013 -> "INTERRUPTED";
            default -> "FAILED";
        };
    }

    public void remove() {
        deletedAt = Instant.now();
        state = "DELETED";
    }
}
