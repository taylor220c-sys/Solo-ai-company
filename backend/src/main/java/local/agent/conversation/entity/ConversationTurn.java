package local.agent.conversation.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "conversation_turn")
public class ConversationTurn {
    @Id
    private UUID id;
    private UUID conversationId;
    private long turnNo;
    private UUID clientRequestId;
    private String userText;
    private String assistantText;
    @JdbcTypeCode(SqlTypes.JSON) private String sources;
    private String status;
    private boolean remoteUnknown;
    private Instant createdAt;
    private Instant finishedAt;
    private Long durationMs;
    private Integer errorCode;

    protected ConversationTurn() {}

    public UUID id() { return id; }
    public long turnNo() { return turnNo; }
    public UUID clientRequestId() { return clientRequestId; }
    public String userText() { return userText; }
    public String assistantText() { return assistantText; }
    public String sources() { return sources; }
    public String status() { return status; }
    public boolean remoteUnknown() { return remoteUnknown; }
    public Instant createdAt() { return createdAt; }
    public Instant finishedAt() { return finishedAt; }
    public Integer errorCode() { return errorCode; }
}
