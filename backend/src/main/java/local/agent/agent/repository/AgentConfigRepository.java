package local.agent.agent.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import local.agent.agent.entity.AgentConfig;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface AgentConfigRepository extends Repository<AgentConfig, UUID> {
    record Choice(UUID id, String name, long revision) {}
    record Summary(UUID id, String name, UUID modelId, boolean enabled, long version,
            long revision, Instant createdAt) {}

    Page<Summary> findAllByOrderByCreatedAtDescIdDesc(Pageable page);
    Page<Choice> findByEnabledTrueOrderByCreatedAtDescIdDesc(Pageable page);
    Optional<AgentConfig> findById(UUID id);

    @Modifying
    @Query(value = """
            insert into agent_config (id, name, model_id, system_prompt)
            values (:id, :name, :modelId, :prompt) on conflict (name) do nothing
            """, nativeQuery = true)
    int create(UUID id, String name, UUID modelId, String prompt);

    @Modifying(clearAutomatically = true)
    @Query("""
            update AgentConfig a set a.name = :name, a.modelId = :modelId, a.systemPrompt = :prompt,
                a.version = a.version + 1, a.revision = :revision
            where a.id = :id and a.version = :version
            """)
    int edit(UUID id, long version, String name, UUID modelId, String prompt, long revision);

    @Modifying(clearAutomatically = true)
    @Query("""
            update AgentConfig a set a.enabled = :enabled, a.version = a.version + 1
            where a.id = :id and a.version = :version
            """)
    int setEnabled(UUID id, long version, boolean enabled);
}
