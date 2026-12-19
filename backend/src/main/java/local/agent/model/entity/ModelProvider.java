package local.agent.model.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "model_provider")
public class ModelProvider {
    @Id
    private UUID id;
    @Column(length = 64)
    private String name;
    private String baseUrl;
    private String authType;
    private Short keyFormat;
    private byte[] nonce;
    private byte[] ciphertext;
    private boolean enabled;
    @Version
    private long version;
    private Instant createdAt;

    protected ModelProvider() {}

    public UUID id() { return id; }
    public String baseUrl() { return baseUrl; }
    public String authType() { return authType; }
    public Short keyFormat() { return keyFormat; }
    public byte[] nonce() { return nonce; }
    public byte[] ciphertext() { return ciphertext; }
    public boolean enabled() { return enabled; }
    public long version() { return version; }
}
