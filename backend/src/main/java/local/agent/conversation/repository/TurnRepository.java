package local.agent.conversation.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import local.agent.conversation.entity.ConversationTurn;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface TurnRepository extends Repository<ConversationTurn, UUID> {
    interface History {
        String getUserText();
        String getAssistantText();
    }

    boolean existsByConversationIdAndClientRequestId(UUID conversationId, UUID clientRequestId);
    Optional<ConversationTurn> findByConversationIdAndClientRequestId(UUID conversationId, UUID clientRequestId);

    @Query("select count(t) from ConversationTurn t where t.conversationId = :session and t.status = 'RUNNING'")
    long running(UUID session);

    @Query("select t.turnNo from ConversationTurn t where t.conversationId = :session and t.id = :id")
    Optional<Long> cursor(UUID session, UUID id);

    List<ConversationTurn> findByConversationIdAndTurnNoLessThanOrderByTurnNoDesc(
            UUID conversationId, long turnNo, Pageable limit);

    @Query("""
            select t.userText as userText, t.assistantText as assistantText from ConversationTurn t
            where t.conversationId = :session and t.turnNo < :number and t.status = 'SUCCEEDED'
            order by t.turnNo desc
            """)
    List<History> history(UUID session, long number, Pageable limit);

    @Modifying
    @Query(value = """
            insert into conversation_turn (id, conversation_id, turn_no, client_request_id, user_text)
            values (:id, :session, :number, :requestId, :text)
            """, nativeQuery = true)
    void start(UUID id, UUID session, long number, UUID requestId, String text);

    @Modifying
    @Query("""
            update ConversationTurn t set t.assistantText = :text, t.status = :status, t.errorCode = :code,
                t.remoteUnknown = :unknown, t.finishedAt = :ended, t.durationMs = :millis, t.sources = :sources
            where t.id = :id and t.conversationId = :session and t.status = 'RUNNING'
            """)
    int finish(UUID session, UUID id, String text, String status, Integer code, boolean unknown,
            Instant ended, long millis, String sources);

    @Modifying
    @Query("""
            update ConversationTurn t set t.status = 'INTERRUPTED', t.errorCode = 4007,
                t.remoteUnknown = true, t.finishedAt = :now where t.status = 'RUNNING'
            """)
    int interruptUnfinished(Instant now);
}
