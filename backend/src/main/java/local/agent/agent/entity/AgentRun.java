package local.agent.agent.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "agent_run")
public class AgentRun {
    @Id private UUID id;
    private UUID agentId;
    private UUID ownerId;
    private long revision;
    private UUID modelId;
    private String systemPrompt;
    private UUID knowledgeBaseId;
    private UUID knowledgeSpaceId;
    private String status;
    private boolean remoteUnknown;
    private Instant createdAt;
    private Instant finishedAt;
    private Long durationMs;
    private Long inputTokens;
    private Long outputTokens;
    private Integer errorCode;

    protected AgentRun() {}
}
