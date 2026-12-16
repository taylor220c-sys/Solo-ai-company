package local.agent.platform.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "platform_user")
public class PlatformUser {
    @Id
    private UUID id;
    @Column(length = 32)
    private String username;
    private String role;
    private boolean enabled;
    private String passwordHash;
    private Instant temporaryUntil;
    @Version
    private long version;
    private Instant createdAt;

    protected PlatformUser() {}

    public UUID id() { return id; }
    public String username() { return username; }
    public String role() { return role; }
    public boolean enabled() { return enabled; }
    public String passwordHash() { return passwordHash; }
    public Instant temporaryUntil() { return temporaryUntil; }
    public long version() { return version; }

    public boolean canSignIn(Instant now) {
        return enabled && (temporaryUntil == null || temporaryUntil.isAfter(now));
    }
}
