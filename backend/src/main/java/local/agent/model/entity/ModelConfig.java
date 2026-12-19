package local.agent.model.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "model_config")
public class ModelConfig {
    @Id
    private UUID id;
    private UUID providerId;
    @Column(length = 256)
    private String remoteModel;
    private String kind;
    private boolean enabled;
    @Version
    private long version;
    private Instant createdAt;

    protected ModelConfig() {}

    public UUID id() { return id; }
    public UUID providerId() { return providerId; }
    public String remoteModel() { return remoteModel; }
    public String kind() { return kind; }
    public boolean enabled() { return enabled; }
    public long version() { return version; }
    public Instant createdAt() { return createdAt; }
}
