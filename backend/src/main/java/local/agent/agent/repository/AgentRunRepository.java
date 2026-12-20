package local.agent.agent.repository;

import java.time.Instant;
import java.util.UUID;

import local.agent.agent.entity.AgentRun;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface AgentRunRepository extends Repository<AgentRun, UUID> {
    @Modifying
    @Query(value = """
            insert into agent_run (id, agent_id, owner_id, revision, model_id, system_prompt,
                knowledge_base_id, knowledge_space_id)
            values (:id, :agentId, :ownerId, :revision, :modelId, :prompt, :baseId, :spaceId)
            """, nativeQuery = true)
    void start(UUID id, UUID agentId, UUID ownerId, long revision, UUID modelId, String prompt,
            UUID baseId, UUID spaceId);

    @Modifying
    @Query("""
            update AgentRun r set r.status = :status, r.remoteUnknown = :unknown, r.finishedAt = :endTime,
                r.durationMs = :durationMs, r.inputTokens = :inputTokens, r.outputTokens = :outputTokens,
                r.errorCode = :error
            where r.id = :id and r.ownerId = :ownerId and r.status = 'RUNNING'
            """)
    int finish(UUID id, UUID ownerId, String status, boolean unknown, Instant endTime, long durationMs,
            Long inputTokens, Long outputTokens, Integer error);

    @Modifying
    @Query("""
            update AgentRun r set r.status = 'INTERRUPTED', r.remoteUnknown = true, r.errorCode = 4007,
                r.finishedAt = :now where r.status = 'RUNNING'
            """)
    int interruptUnfinished(Instant now);
}
