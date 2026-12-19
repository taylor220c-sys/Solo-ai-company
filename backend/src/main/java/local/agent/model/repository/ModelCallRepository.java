package local.agent.model.repository;

import java.time.Instant;
import java.util.UUID;

import local.agent.model.entity.ModelCall;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface ModelCallRepository extends Repository<ModelCall, UUID> {
    @Modifying
    @Query(value = """
            insert into model_call (id, request_id, attempt, owner_id, model_id, provider_version,
                model_version, streaming, status, remote_unknown, created_at)
            values (:id, :requestId, :attempt, :owner, :model, :providerVersion,
                :modelVersion, :streaming, 'RUNNING', false, now())
            """, nativeQuery = true)
    void start(UUID id, UUID requestId, short attempt, UUID owner, UUID model,
            long providerVersion, long modelVersion, boolean streaming);

    @Modifying
    @Query("""
            update ModelCall c set c.status = :status, c.remoteUnknown = :unknown, c.finishedAt = :endTime,
                c.firstResponseMs = :firstMs, c.durationMs = :durationMs, c.inputTokens = :inputTokens,
                c.outputTokens = :outputTokens, c.errorCode = :error
            where c.id = :id and c.status = 'RUNNING'
            """)
    int finish(UUID id, String status, boolean unknown, Instant endTime, Long firstMs,
            long durationMs, Long inputTokens, Long outputTokens, Integer error);

    @Modifying
    @Query("""
            update ModelCall c set c.status = 'INTERRUPTED', c.remoteUnknown = true,
                c.finishedAt = :now where c.status = 'RUNNING'
            """)
    int interruptUnfinished(Instant now);
}
