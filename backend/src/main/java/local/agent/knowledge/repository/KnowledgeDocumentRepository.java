package local.agent.knowledge.repository;

import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import local.agent.knowledge.entity.KnowledgeDocument;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface KnowledgeDocumentRepository extends Repository<KnowledgeDocument, UUID> {
    KnowledgeDocument save(KnowledgeDocument document);
    Optional<KnowledgeDocument> findByBaseIdAndIdAndStateNot(UUID baseId, UUID id, String state);
    Page<KnowledgeDocument> findByBaseIdAndStateNotOrderByCreatedAtDescIdDesc(
            UUID baseId, String state, Pageable page);
    boolean existsByBaseIdAndState(UUID baseId, String state);
    long countByBaseIdAndStateAndIdIn(UUID baseId, String state, Set<UUID> ids);

    List<KnowledgeDocument> findByBaseIdAndStateOrderById(UUID baseId, String state, Pageable page);

    @Query("""
            select d from KnowledgeDocument d where d.baseId = :baseId and d.state = 'READY'
                and d.id > :afterId order by d.id
            """)
    List<KnowledgeDocument> published(UUID baseId, UUID afterId, Pageable page);

    @Modifying
    @Query("update KnowledgeDocument d set d.state = 'INTERRUPTED' where d.state in ('UPLOADING','PENDING')")
    int interruptWrites();
}
