package local.agent.knowledge.repository;

import java.util.Optional;
import java.util.UUID;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Pageable;

import local.agent.knowledge.entity.KnowledgeTask;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface KnowledgeTaskRepository extends Repository<KnowledgeTask, UUID> {
    KnowledgeTask save(KnowledgeTask task);
    Optional<KnowledgeTask> findById(UUID id);
    Optional<KnowledgeTask> findByIdAndBaseIdAndOwnerId(UUID id, UUID baseId, UUID ownerId);

    @Query("""
            select count(t) from KnowledgeTask t where t.baseId = :baseId
                and t.status in ('UPLOADING','QUEUED','RUNNING')
            """)
    long active(UUID baseId);

    List<KnowledgeTask> findByBaseIdAndOwnerIdOrderByCreatedAtDescIdDesc(UUID baseId, UUID ownerId, Pageable page);

    @Query("""
            select t from KnowledgeTask t where t.baseId = :baseId and t.ownerId = :ownerId
                and (t.createdAt, t.id) < (:before, :cursor)
            order by t.createdAt desc, t.id desc
            """)
    List<KnowledgeTask> recent(UUID baseId, UUID ownerId, Instant before, UUID cursor, Pageable page);

    @Modifying
    @Query("""
            update KnowledgeTask t set t.remoteUnknown = case when t.status = 'RUNNING' then true else false end,
                t.inputTokens = null, t.status = 'INTERRUPTED', t.errorCode = 7013, t.finishedAt = :now
                where t.status in ('UPLOADING','QUEUED','RUNNING')
            """)
    int interruptWrites(Instant now);
}
