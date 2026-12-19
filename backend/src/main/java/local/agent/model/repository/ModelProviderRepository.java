package local.agent.model.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import local.agent.model.entity.ModelProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface ModelProviderRepository extends Repository<ModelProvider, UUID> {
    interface Summary {
        UUID getId();
        String getName();
        String getBaseUrl();
        String getAuthType();
        boolean getEnabled();
        long getVersion();
        Instant getCreatedAt();
    }

    Page<Summary> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);
    Optional<Summary> findSummaryById(UUID id);
    Optional<ModelProvider> findById(UUID id);
    Optional<ModelProvider> findFirstByAuthTypeOrderByCreatedAtAscIdAsc(String authType);

    @Modifying
    @Query(value = """
            insert into model_provider (id, name, base_url, auth_type, key_format, nonce, ciphertext)
            values (:id, :name, :baseUrl, :authType, :keyFormat, :nonce, :ciphertext)
            on conflict (name) do nothing
            """, nativeQuery = true)
    int insertProvider(UUID id, String name, String baseUrl, String authType, Short keyFormat,
            byte[] nonce, byte[] ciphertext);

    @Modifying(clearAutomatically = true)
    @Query("""
            update ModelProvider p set p.nonce = :nonce, p.ciphertext = :ciphertext, p.version = p.version + 1
            where p.id = :id and p.version = :version and p.authType = 'BEARER'
            """)
    int replaceCredential(UUID id, long version, byte[] nonce, byte[] ciphertext);

    @Modifying
    @Query("""
            update ModelProvider p set p.enabled = :enabled, p.version = p.version + 1
            where p.id = :id and p.version = :version
            """)
    int updateStatus(UUID id, long version, boolean enabled);
}
