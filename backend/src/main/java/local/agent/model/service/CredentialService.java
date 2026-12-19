package local.agent.model.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import local.agent.model.api.ModelException;
import local.agent.model.entity.ModelProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import static java.nio.charset.StandardCharsets.UTF_8;

@Service
class CredentialService {
    private static final short FORMAT = 1;
    private static final int KEY_BYTES = 32;
    private final SecureRandom random = new SecureRandom();
    private final Path keyFile;
    private final int maxKeyBytes;

    CredentialService(@Value("${platform.model.key-file}") String keyFile,
            @Value("${platform.model.max-key-bytes}") int maxKeyBytes) {
        if (maxKeyBytes < 1) {
            throw new IllegalArgumentException("Positive credential limit required");
        }
        this.keyFile = Path.of(keyFile);
        this.maxKeyBytes = maxKeyBytes;
    }

    record Sealed(short format, byte[] nonce, byte[] ciphertext) {}

    Sealed seal(UUID id, String url, String apiKey, ModelProvider existing) {
        if (apiKey == null || apiKey.isEmpty() || apiKey.length() > maxKeyBytes
                || apiKey.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new ModelException(2000);
        }
        var key = masterKey();
        if (existing != null) {
            // A wrong replacement master key must never overwrite a usable credential.
            byte[] verified = decrypt(key, existing.id(), existing.baseUrl(), credential(existing));
            Arrays.fill(verified, (byte) 0);
        }
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] plain = apiKey.getBytes(UTF_8);
        try {
            return new Sealed(FORMAT, nonce, crypt(Cipher.ENCRYPT_MODE, key, id, url, nonce, plain));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    static Sealed credential(ModelProvider provider) {
        if (provider.keyFormat() == null) {
            throw new ModelException(2007);
        }
        return new Sealed(provider.keyFormat(), provider.nonce(), provider.ciphertext());
    }

    String open(UUID id, String url, Sealed value) {
        byte[] plain = decrypt(masterKey(), id, url, value);
        try {
            return new String(plain, UTF_8);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static byte[] decrypt(SecretKeySpec key, UUID id, String url, Sealed value) {
        if (value.format() != FORMAT || value.nonce() == null || value.nonce().length != 12
                || value.ciphertext() == null || value.ciphertext().length <= 16) {
            throw new ModelException(2007);
        }
        return crypt(Cipher.DECRYPT_MODE, key, id, url, value.nonce(), value.ciphertext());
    }

    private static byte[] crypt(int mode, SecretKeySpec key, UUID id, String url, byte[] nonce, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(("v" + FORMAT + "|" + id + "|" + url).getBytes(UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException error) {
            throw new ModelException(2007);
        }
    }

    private SecretKeySpec masterKey() {
        try (var file = Files.newInputStream(keyFile)) {
            byte[] key = file.readNBytes(KEY_BYTES + 1);
            try {
                if (key.length != KEY_BYTES) {
                    throw new ModelException(2007);
                }
                return new SecretKeySpec(key, "AES");
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (IOException | SecurityException error) {
            throw new ModelException(2007);
        }
    }
}
