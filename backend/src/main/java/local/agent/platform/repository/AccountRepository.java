package local.agent.platform.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import local.agent.platform.entity.PlatformUser;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface AccountRepository extends Repository<PlatformUser, UUID> {
    Optional<PlatformUser> findByUsername(String username);
    Optional<PlatformUser> findById(UUID id);

    interface Summary {
        UUID getId();
        String getUsername();
        String getRole();
        boolean getEnabled();
        Instant getTemporaryUntil();
        Instant getCreatedAt();
        long getVersion();
    }

    Optional<Summary> findSummaryById(UUID id);
    Page<Summary> findByRoleOrderByCreatedAtDescIdDesc(String role, Pageable pageable);

    @Query("""
            select count(u) > 0 from PlatformUser u
            where u.id = :id and u.version = :version and u.enabled = true
              and (u.temporaryUntil is null or u.temporaryUntil > :now)
            """)
    boolean isCurrent(UUID id, long version, Instant now);

    @Modifying
    @Query(value = """
            insert into platform_user (id, username, role, password_hash, temporary_until)
            select :id, :username, 'ADMIN', :hash, :until
            where not exists (select 1 from platform_user)
            on conflict do nothing
            """, nativeQuery = true)
    int initializeAdmin(UUID id, String username, String hash, Instant until);

    // Leave the role to the database default. app_runtime has no INSERT privilege on that column.
    @Modifying
    @Query(value = """
            insert into platform_user (id, username, password_hash, temporary_until)
            values (:id, :username, :hash, :until)
            on conflict (username) do nothing
            """, nativeQuery = true)
    int insertUser(UUID id, String username, String hash, Instant until);

    @Modifying
    @Query("""
            update PlatformUser u set u.passwordHash = :hash, u.temporaryUntil = :until,
                u.version = u.version + 1 where u.id = :id and u.version = :version
            """)
    int updatePassword(UUID id, long version, String hash, Instant until);

    @Modifying
    @Query("""
            update PlatformUser u set u.enabled = :enabled, u.version = u.version + 1
            where u.id = :id and u.version = :version and u.role = 'USER'
            """)
    int updateStatus(UUID id, long version, boolean enabled);
}
