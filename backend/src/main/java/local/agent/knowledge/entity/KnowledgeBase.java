package local.agent.knowledge.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class KnowledgeBase {
    @Id
    private UUID id;
    @Column(updatable = false)
    private String name;
    private UUID embeddingModelId;
    private UUID spaceId;
    private Integer dimension;
    @Column(updatable = false)
    private String metric;
    private boolean enabled;
    private String state;
    private long version;
    @Column(updatable = false)
    private Instant createdAt;

    protected KnowledgeBase() {}

    public UUID id() { return id; }
    public String name() { return name; }
    public UUID embeddingModelId() { return embeddingModelId; }
    public UUID spaceId() { return spaceId; }
    public Integer dimension() { return dimension; }
    public String metric() { return metric; }
    public boolean enabled() { return enabled; }
    public String state() { return state; }
    public long version() { return version; }
    public Instant createdAt() { return createdAt; }

    public void bump() { version++; }
    public boolean ready() { return enabled && state.equals("READY"); }
    public void enable(boolean value) { enabled = value; }

    public void rebuild(UUID model) {
        embeddingModelId = model;
        spaceId = UUID.randomUUID();
        dimension = null;
        state = "REBUILDING";
    }

    public void finishRebuild(boolean success) { state = success ? "READY" : "BLOCKED"; }
    public void setDimension(int value) {
        if (dimension != null && dimension != value) throw new IllegalStateException("Dimension already set");
        dimension = value;
    }
}
