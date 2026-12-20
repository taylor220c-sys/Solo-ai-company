package local.agent.knowledge.repository;

import java.util.List;
import java.util.UUID;

import local.agent.knowledge.entity.KnowledgeDocument;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Vector operations stay on the database side. No vector conversion in the ORM. */
public interface KnowledgeChunkRepository extends Repository<KnowledgeDocument, UUID> {
    @Modifying
    @Query(value = """
            insert into knowledge_chunk (id, base_id, document_id, task_id, space_id, ordinal, content, dimension, embedding)
            select gen_random_uuid(), :baseId, :documentId, :taskId, :spaceId, r.ordinal, r.content, :dimension,
                cast(r.embedding as vector)
            from jsonb_to_recordset(cast(:rows as jsonb)) as r(ordinal integer, content text, embedding text)
            """, nativeQuery = true)
    int append(UUID baseId, UUID documentId, UUID taskId, UUID spaceId, int dimension, String rows);

    interface Match {
        UUID getDocumentId();
        UUID getChunkId();
        String getFileName();
        int getOrdinal();
        String getContent();
    }

    @Query(value = "select set_config('statement_timeout', cast(:millis as text), true)", nativeQuery = true)
    String limitQuery(long millis);

    @Query(value = """
            with eligible as materialized (
                select c.id, c.embedding
                from knowledge_base b
                join knowledge_chunk c on c.base_id = b.id and c.space_id = b.space_id and c.dimension = b.dimension
                join knowledge_task t on t.id = c.task_id and t.base_id = b.id and t.space_id = b.space_id
                    and t.embedding_model_id = b.embedding_model_id
                join knowledge_document d on d.id = c.document_id and d.base_id = b.id
                where b.id = :baseId and b.enabled and b.state = 'READY'
                    and b.space_id = :spaceId and b.version = :version and b.dimension = :dimension
                    and b.embedding_model_id = :modelId and t.status = 'SUCCEEDED'
                    and (t.kind = 'REBUILD' or t.document_id = d.id)
                    and d.state = 'READY' and d.deleted_at is null
            ), best as materialized (
                select id, embedding <=> cast(:vector as vector) as distance
                from eligible
                order by distance, id limit :topK
            )
            select d.id as "documentId", c.id as "chunkId", d.file_name as "fileName", c.ordinal, c.content
            from best join knowledge_chunk c on c.id = best.id join knowledge_document d on d.id = c.document_id
            where best.distance between 0 and 2 and 1 - best.distance > :threshold
            order by best.distance, best.id
            """, nativeQuery = true)
    List<Match> search(UUID baseId, UUID spaceId, UUID modelId, long version, int dimension,
            String vector, double threshold, int topK);

    @Modifying
    @Query(value = """
            delete from knowledge_chunk where base_id = :baseId and id in (
                select c.id from knowledge_chunk c join knowledge_task t on t.id = c.task_id and t.base_id = c.base_id
                where c.base_id = :baseId and t.id <> :taskId and t.finished_at is not null and
                    ((:rebuild = true and c.space_id <> :spaceId) or
                     (:rebuild = false and c.document_id = :documentId and t.status <> 'SUCCEEDED'))
                limit :batch)
            """, nativeQuery = true)
    int cleanReplaced(UUID baseId, UUID taskId, UUID spaceId, UUID documentId, boolean rebuild, int batch);
}
