package local.agent.platform.service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;

import static org.springframework.security.crypto.password.Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256;

@Service
class PasswordService {
    private static final String FORMAT = "pbkdf2-sha256-v1";
    private final AuthSettings settings;
    private final Semaphore capacity;
    private final Map<String, Attempts> attempts = new HashMap<>();
    private final String dummy;

    PasswordService(AuthSettings settings) {
        this.settings = settings;
        this.capacity = new Semaphore(settings.maxConcurrent());
        this.dummy = encode(UUID.randomUUID().toString());
    }

    private static boolean validLength(String password) {
        int length = password.codePointCount(0, password.length());
        return length >= 15 && length <= 128;
    }

    String encode(String password) {
        if (!validLength(password)) {
            throw new AccountException(1000);
        }
        return compute(() -> FORMAT + "$" + settings.iterations() + "$"
                + encoder(settings.iterations()).encode(password));
    }

    void verify(String username, String password, String hash, boolean active, int failureCode) {
        compute(() -> {
            reserve(username);
            boolean success = false;
            try {
                // An unknown account still incurs one password check.
                String[] parts = (hash == null ? dummy : hash).split("\\$", 3);
                if (parts.length != 3 || !FORMAT.equals(parts[0])) {
                    throw new AccountException(1099);
                }
                int rounds = Integer.parseInt(parts[1]);
                if (rounds < AuthSettings.MIN_ITERATIONS || rounds > settings.iterations()) {
                    throw new AccountException(1099);
                }
                success = validLength(password)
                        && encoder(rounds).matches(password, parts[2]) && hash != null && active;
                if (!success) {
                    throw new AccountException(failureCode);
                }
                return null;
            } finally {
                finish(username, success);
            }
        });
    }

    private static Pbkdf2PasswordEncoder encoder(int rounds) {
        return new Pbkdf2PasswordEncoder("", 16, rounds, PBKDF2WithHmacSHA256);
    }

    private <T> T compute(Supplier<T> operation) {
        if (!capacity.tryAcquire()) {
            throw new AccountException(1011);
        }
        try {
            return operation.get();
        } finally {
            capacity.release();
        }
    }

    // Only counters are synchronized. Never hold the monitor during password computation.
    private synchronized void reserve(String name) {
        Instant now = Instant.now();
        attempts.values().removeIf(a -> a.inFlight == 0 && !a.expires.isAfter(now));
        if (!attempts.containsKey(name) && attempts.size() >= settings.maxTracked()) {
            throw new AccountException(1011);
        }
        Attempts entry = attempts.computeIfAbsent(name, ignored -> new Attempts());
        if (entry.failures + entry.inFlight >= settings.maxFailures()) {
            throw new AccountException(1011);
        }
        entry.inFlight++;
    }

    private synchronized void finish(String name, boolean success) {
        Attempts entry = attempts.get(name);
        entry.inFlight--;
        entry.failures = success ? 0 : entry.failures + 1;
        entry.expires = Instant.now().plus(settings.cooldown());
        if (entry.failures == 0 && entry.inFlight == 0) {
            attempts.remove(name);
        }
    }

    private static class Attempts {
        int inFlight;
        int failures;
        Instant expires = Instant.MIN;
    }
}
