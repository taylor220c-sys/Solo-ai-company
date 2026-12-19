package local.agent.model.repository;

import java.util.Optional;
import java.util.UUID;

import local.agent.model.entity.ModelConfig;
import local.agent.model.entity.ModelProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface ModelConfigRepository extends Repository<ModelConfig, UUID> {
    interface Selection {
        ModelConfig getConfig();
        ModelProvider getProvider();
    }

    Optional<ModelConfig> findById(UUID id);
    Page<ModelConfig> findByProviderIdOrderByCreatedAtDescIdDesc(UUID providerId, Pageable pageable);

    @Query("""
            select m as config, p as provider from ModelConfig m
            join ModelProvider p on m.providerId = p.id where m.id = :id
            """)
    Optional<Selection> findSelection(UUID id);

    @Modifying
    @Query(value = """
            insert into model_config (id, provider_id, remote_model, kind)
            values (:id, :providerId, :remoteModel, :kind)
            on conflict (provider_id, kind, remote_model) do nothing
            """, nativeQuery = true)
    int insertModel(UUID id, UUID providerId, String remoteModel, String kind);

    @Modifying(clearAutomatically = true)
    @Query("""
            update ModelConfig m set m.enabled = :enabled, m.version = m.version + 1
            where m.id = :id and m.version = :version
            """)
    int updateStatus(UUID id, long version, boolean enabled);
}
