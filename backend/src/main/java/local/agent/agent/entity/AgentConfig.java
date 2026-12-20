package local.agent.agent.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "agent_config")
public class AgentConfig {
    @Id private UUID id;
    @Column(length = 64) private String name;
    private UUID modelId;
    private String systemPrompt;
    private UUID knowledgeBaseId;
    private UUID knowledgeSpaceId;
    private boolean enabled;
    @Version private long version;
    private long revision;
    private Instant createdAt;

    protected AgentConfig() {}

    public UUID id() { return id; }
    public String name() { return name; }
    public UUID modelId() { return modelId; }
    public String systemPrompt() { return systemPrompt; }
    public UUID knowledgeBaseId() { return knowledgeBaseId; }
    public UUID knowledgeSpaceId() { return knowledgeSpaceId; }
    public boolean enabled() { return enabled; }
    public long version() { return version; }
    public long revision() { return revision; }
    public Instant createdAt() { return createdAt; }
}
