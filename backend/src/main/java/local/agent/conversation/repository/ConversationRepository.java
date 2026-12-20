package local.agent.conversation.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;
import local.agent.conversation.entity.ConversationSession;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface ConversationRepository extends Repository<ConversationSession, UUID> {
    Optional<ConversationSession> findByIdAndOwnerId(UUID id, UUID ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ConversationSession> findLockedByIdAndOwnerId(UUID id, UUID ownerId);

    List<ConversationSession> findByOwnerIdOrderByCreatedAtDescIdDesc(UUID ownerId, Pageable limit);

    @Query("""
            select s from ConversationSession s where s.ownerId = :owner
                and (s.createdAt, s.id) < (:time, :id) order by s.createdAt desc, s.id desc
            """)
    List<ConversationSession> before(UUID owner, Instant time, UUID id, Pageable limit);

    @Modifying
    @Query(value = """
            insert into conversation_session (id, owner_id, agent_id, revision, agent_name)
            values (:id, :owner, :agentId, :revision, :name)
            """, nativeQuery = true)
    void create(UUID id, UUID owner, UUID agentId, long revision, String name);

    @Modifying
    @Query("update ConversationSession s set s.lastTurnNo = :number where s.id = :id and s.ownerId = :owner")
    int advance(UUID id, UUID owner, long number);
}
