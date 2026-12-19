package local.agent.model.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "model_call")
public class ModelCall {
    @Id private UUID id;
    private UUID requestId;
    private short attempt;
    private UUID ownerId;
    private UUID modelId;
    private long providerVersion;
    private long modelVersion;
    private boolean streaming;
    private String status;
    private boolean remoteUnknown;
    private Instant createdAt;
    private Instant finishedAt;
    private Long firstResponseMs;
    private Long durationMs;
    private Long inputTokens;
    private Long outputTokens;
    private Integer errorCode;

    protected ModelCall() {}
}
