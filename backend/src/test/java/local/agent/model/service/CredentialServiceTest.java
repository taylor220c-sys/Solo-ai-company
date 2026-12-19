package local.agent.model.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import local.agent.model.api.ModelException;
import local.agent.model.entity.ModelProvider;
import local.agent.model.service.CredentialService.Sealed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialServiceTest {
    private static final String URL = "https://api.example.invalid/v1";
    private final UUID id = UUID.randomUUID();
    private final String secret = UUID.randomUUID().toString();
    private final byte[] originalKey = new byte[32];
    @TempDir Path directory;
    private Path file;
    private CredentialService service;

    @BeforeEach
    void setUp() throws IOException {
        file = directory.resolve("model_key");
        new SecureRandom().nextBytes(originalKey);
        Files.write(file, originalKey);
        service = new CredentialService(file.toString(), secret.length());
    }

    @Test
    void encryptsIndependentlyAndBindsToOneConnectionAndRoot() {
        var first = service.seal(id, URL, secret, null);
        var second = service.seal(id, URL, secret, null);
        assertEquals(12, first.nonce().length);
        assertEquals(secret.getBytes(UTF_8).length + 16, first.ciphertext().length);
        assertFalse(Arrays.equals(first.nonce(), second.nonce()));
        assertFalse(Arrays.equals(first.ciphertext(), second.ciphertext()));
        assertFalse(new String(first.ciphertext(), UTF_8).contains(secret));
        assertTrue(secret.equals(service.open(id, URL, first)));
        unavailable(() -> service.open(UUID.randomUUID(), URL, first));
        unavailable(() -> service.open(id, URL + "/other", first));
        var target = new ModelConfigService.Target(id, 0, 0, URL, secret, "model", "CHAT");
        assertFalse(target.toString().contains(secret));
    }

    @Test
    void rejectsChangedOrIncompleteStoredValues() {
        var value = service.seal(id, URL, secret, null);
        var bytes = value.ciphertext();
        for (int offset : new int[] {0, bytes.length - 1}) {
            var changed = bytes.clone();
            changed[offset] ^= 1;
            unavailable(() -> service.open(id, URL, new Sealed(value.format(), value.nonce(), changed)));
        }
        var nonce = value.nonce().clone();
        nonce[0] ^= 1;
        unavailable(() -> service.open(id, URL, new Sealed(value.format(), nonce, bytes)));
        unavailable(() -> service.open(id, URL, new Sealed((short) 2, value.nonce(), bytes)));
        unavailable(() -> service.open(id, URL, new Sealed(value.format(), new byte[11], bytes)));
        unavailable(() -> service.open(id, URL, new Sealed(value.format(), nonce, new byte[16])));
    }

    @Test
    void verifiesThePreviousCredentialBeforeRotationAndSupportsRestore() throws IOException {
        var old = service.seal(id, URL, secret, null);
        var provider = new ModelProvider() {
            @Override public UUID id() { return id; }
            @Override public String baseUrl() { return URL; }
            @Override public Short keyFormat() { return old.format(); }
            @Override public byte[] nonce() { return old.nonce(); }
            @Override public byte[] ciphertext() { return old.ciphertext(); }
        };
        String replacement = UUID.randomUUID().toString();
        byte[] wrongKey = originalKey.clone();
        wrongKey[0] ^= 1;
        Files.write(file, wrongKey);
        unavailable(() -> service.open(id, URL, old));
        unavailable(() -> service.seal(id, URL, replacement, provider));
        unavailable(() -> service.seal(UUID.randomUUID(), URL, replacement, provider));

        Files.write(file, originalKey);
        assertTrue(secret.equals(service.open(id, URL, old)));
        var rotated = service.seal(id, URL, replacement, provider);
        assertTrue(replacement.equals(service.open(id, URL, rotated)));
    }

    @Test
    void rejectsMissingOrWrongSizedMasterKeysWithoutGeneratingNewOnes() throws IOException {
        var original = service.seal(id, URL, secret, null);
        Files.delete(file);
        unavailable(() -> service.open(id, URL, original));
        unavailable(() -> service.seal(id, URL, secret, null));
        assertFalse(Files.exists(file));
        for (int length : new int[] {0, 31, 33}) {
            Files.write(file, new byte[length]);
            unavailable(() -> service.open(id, URL, original));
            unavailable(() -> service.seal(id, URL, secret, null));
            assertEquals(length, Files.size(file));
        }
    }

    @Test
    void rejectsEmptyOversizeAndInvalidHeaderValues() {
        for (String value : List.of("", " ", secret + "x", "has space", "header\r\nvalue", "含非 ASCII")) {
            var failure = assertThrows(ModelException.class, () -> service.seal(id, URL, value, null));
            assertEquals(2000, failure.code());
        }
    }

    private void unavailable(Executable action) {
        var failure = assertThrows(ModelException.class, action);
        assertEquals(2007, failure.code());
        assertEquals(503, failure.status());
        assertFalse(failure.getMessage().contains(secret));
        assertFalse(failure.getMessage().contains(file.toString()));
        assertNull(failure.getCause());
    }
}
