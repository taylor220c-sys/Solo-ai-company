package local.agent.conversation.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "conversation_session")
public class ConversationSession {
    @Id
    private UUID id;
    private UUID ownerId;
    private UUID agentId;
    private long revision;
    private String agentName;
    private long lastTurnNo;
    private Instant createdAt;

    protected ConversationSession() {}

    public UUID id() { return id; }
    public UUID agentId() { return agentId; }
    public long revision() { return revision; }
    public String agentName() { return agentName; }
    public long lastTurnNo() { return lastTurnNo; }
    public Instant createdAt() { return createdAt; }
}
