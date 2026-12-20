package local.agent.knowledge.repository;

import java.util.Optional;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import local.agent.knowledge.entity.KnowledgeBase;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface KnowledgeBaseRepository extends Repository<KnowledgeBase, UUID> {
    Page<KnowledgeBase> findAllByOrderByCreatedAtDescIdDesc(Pageable page);
    Optional<KnowledgeBase> findById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from KnowledgeBase b where b.id = :id")
    Optional<KnowledgeBase> lock(UUID id);

    @Modifying
    @Query(value = """
            insert into knowledge_base (id, name, embedding_model_id, space_id)
            values (:id, :name, :modelId, :spaceId) on conflict (name) do nothing
            """, nativeQuery = true)
    int create(UUID id, String name, UUID modelId, UUID spaceId);

    @Modifying
    @Query("""
            update KnowledgeBase b set b.state = case when b.state = 'REBUILDING' then 'BLOCKED' else b.state end,
                b.version = b.version + 1 where b.state = 'REBUILDING' or b.id in
                (select t.baseId from KnowledgeTask t where t.status in ('UPLOADING','QUEUED','RUNNING'))
            """)
    int interruptWrites();
}
