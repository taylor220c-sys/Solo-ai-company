package local.agent.platform.service;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import local.agent.platform.api.UserIdentity;
import local.agent.platform.entity.PlatformUser;
import local.agent.platform.repository.AccountRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AccountService {
    private static final Pattern USERNAME = Pattern.compile("[a-zA-Z0-9_-]{3,32}");
    private final AccountRepository users;
    private final PasswordService passwords;
    private final AuthSettings settings;
    private final TransactionTemplate transaction;

    AccountService(AccountRepository users, PasswordService passwords, AuthSettings settings,
            TransactionTemplate transaction) {
        this.users = users;
        this.passwords = passwords;
        this.settings = settings;
        this.transaction = transaction;
    }

    public record Session(UserIdentity identity, long version) implements Principal {
        @Override
        public String getName() {
            return identity.username();
        }
    }

    public record UserRow(UUID id, String username, String role, boolean mustChangePassword,
            boolean enabled, Instant createdAt) {
        static UserRow from(AccountRepository.Summary user) {
            return new UserRow(user.getId(), user.getUsername(), user.getRole(),
                    user.getTemporaryUntil() != null, user.getEnabled(), user.getCreatedAt());
        }
    }

    public record PageResult<T>(List<T> list, long total, int page, int pageSize) {}

    public Session login(String username, String password) {
        String name = normalize(username, 1003);
        PlatformUser user = users.findByUsername(name).orElse(null);
        passwords.verify(name, password, user == null ? null : user.passwordHash(),
                user != null && user.canSignIn(Instant.now()), 1003);
        if (!users.isCurrent(user.id(), user.version(), Instant.now())) {
            throw new AccountException(1003);
        }
        return new Session(new UserIdentity(user.id(), name, user.role(), user.temporaryUntil() != null),
                user.version());
    }

    public boolean isCurrent(Session session) {
        return users.isCurrent(session.identity().id(), session.version(), Instant.now());
    }

    public void changePassword(Session session, String current, String next) {
        PlatformUser user = users.findById(session.identity().id()).orElseThrow(() -> new AccountException(1002));
        if (session.version() != user.version() || !user.canSignIn(Instant.now())) {
            throw new AccountException(1002);
        }
        passwords.verify(user.username(), current, user.passwordHash(), true, 1001);
        if (current.equals(next)) {
            throw new AccountException(1000);
        }
        String hash = passwords.encode(next);
        transaction.executeWithoutResult(status -> {
            if (!user.canSignIn(Instant.now())) {
                throw new AccountException(1002);
            }
            changed(users.updatePassword(user.id(), session.version(), hash, null));
        });
    }

    public PageResult<UserRow> list(Session actor, int page, int pageSize) {
        requireAdmin(actor);
        if (page < 1 || pageSize < 1 || pageSize > 100 || (long) (page - 1) * pageSize > Integer.MAX_VALUE) {
            throw new AccountException(1000);
        }
        var rows = users.findByRoleOrderByCreatedAtDescIdDesc("USER", PageRequest.of(page - 1, pageSize));
        return new PageResult<>(rows.stream().map(UserRow::from).toList(), rows.getTotalElements(), page, pageSize);
    }

    public UserRow create(Session actor, String username, String initialPassword) {
        requireAdmin(actor);
        String name = normalize(username, 1000);
        String hash = passwords.encode(initialPassword);
        UUID id = UUID.randomUUID();
        return transaction.execute(status -> {
            if (users.insertUser(id, name, hash, expiry()) == 0) {
                throw new AccountException(1008);
            }
            return UserRow.from(summary(id));
        });
    }

    public UserRow setEnabled(Session actor, UUID id, boolean enabled) {
        requireAdmin(actor);
        return transaction.execute(status -> {
            var user = summary(id);
            if (!user.getRole().equals("USER")) {
                throw new AccountException(1004);
            }
            if (user.getEnabled() == enabled) {
                return UserRow.from(user);
            }
            changed(users.updateStatus(id, user.getVersion(), enabled));
            return UserRow.from(summary(id));
        });
    }

    public void initializeAdmin(String username, String password) {
        String name = normalize(username, 1000);
        String hash = passwords.encode(password);
        transaction.executeWithoutResult(status -> {
            if (users.initializeAdmin(UUID.randomUUID(), name, hash, expiry()) == 0) {
                throw new AccountException(1008);
            }
        });
    }

    public void resetPassword(String username, String password) {
        PlatformUser user = users.findByUsername(normalize(username, 1000))
                .orElseThrow(() -> new AccountException(1007));
        String hash = passwords.encode(password);
        transaction.executeWithoutResult(status ->
                changed(users.updatePassword(user.id(), user.version(), hash, expiry())));
    }

    private static void requireAdmin(Session actor) {
        if (actor.identity().mustChangePassword()) {
            throw new AccountException(1005);
        }
        if (!actor.identity().role().equals("ADMIN")) {
            throw new AccountException(1004);
        }
    }

    private AccountRepository.Summary summary(UUID id) {
        return users.findSummaryById(id).orElseThrow(() -> new AccountException(1007));
    }

    private static String normalize(String name, int errorCode) {
        if (!USERNAME.matcher(name).matches()) {
            throw new AccountException(errorCode);
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private Instant expiry() {
        return Instant.now().plus(settings.temporaryLifetime());
    }

    private static void changed(int rows) {
        if (rows != 1) {
            throw new AccountException(1009);
        }
    }
}
