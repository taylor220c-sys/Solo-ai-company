package local.agent.platform.service;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PasswordServiceTest {
    private static PasswordService service(int iterations) {
        return new PasswordService(new AuthSettings(Duration.ofHours(24), iterations, 2,
                3, Duration.ofMinutes(5), 1));
    }

    @Test
    void countsCodePointsAndPreservesSpacesAndOldHashes() {
        PasswordService original = service(AuthSettings.MIN_ITERATIONS);
        String minimum = "🦊".repeat(14) + " ";
        assertEquals(1000, assertThrows(AccountException.class,
                () -> original.encode(minimum.strip())).code());
        assertEquals(1000, assertThrows(AccountException.class,
                () -> original.encode("🦊".repeat(129))).code());
        original.encode("🦊".repeat(128));

        String hash = original.encode(minimum);
        assertNotEquals(hash, original.encode(minimum));
        PasswordService upgraded = service(AuthSettings.MIN_ITERATIONS + 1);
        assertEquals(1003, assertThrows(AccountException.class,
                () -> upgraded.verify("alice", minimum.strip(), hash, true, 1003)).code());
        assertEquals(1003, assertThrows(AccountException.class,
                () -> upgraded.verify("alice", "🦊".repeat(129), hash, true, 1003)).code());
        upgraded.verify("alice", minimum, hash, true, 1003);
    }

    @Test
    void successfulLoginFreesSpaceInBoundedFailureHistory() {
        PasswordService passwords = service(AuthSettings.MIN_ITERATIONS);
        String password = "temporary test value";
        String hash = passwords.encode(password);
        assertEquals(1003, assertThrows(AccountException.class,
                () -> passwords.verify("alice", "wrong", hash, true, 1003)).code());
        assertEquals(1011, assertThrows(AccountException.class,
                () -> passwords.verify("bob", password, hash, true, 1003)).code());
        passwords.verify("alice", password, hash, true, 1003);
        passwords.verify("bob", password, hash, true, 1003);
    }
}
