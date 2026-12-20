package local.agent.platform.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import local.agent.platform.api.FileStorage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

@Service
class LocalFileService implements FileStorage {

    private final Path root;
    private final long maxBytes;

    LocalFileService(@Value("${platform.files.root}") String root,
            @Value("${platform.files.max-bytes}") long maxBytes) {
        if (root.isBlank() || maxBytes <= 0) {
            throw new IllegalArgumentException("A storage directory and positive file size limit are required");
        }
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
    }

    @Override
    public UUID store(InputStream content) throws IOException {
        UUID id = UUID.randomUUID();
        writeNew(id, content);
        return id;
    }

    @Override
    public void writeNew(UUID id, InputStream content) throws IOException {
        Files.createDirectories(root);
        Path target = resolve(id);
        // Only the writer that created this staging file may remove it on failure.
        Path staging = root.resolve(id + ".part");
        var output = Files.newOutputStream(staging, CREATE_NEW, NOFOLLOW_LINKS);
        try {
            try (output) {
                copyLimited(content, output);
            }
            Files.move(staging, target);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(staging);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void copyLimited(InputStream content, OutputStream output) throws IOException {
        long remaining = maxBytes;
        byte[] buffer = new byte[8192];
        while (remaining > 0) {
            int count = content.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (count == -1) {
                return;
            }
            output.write(buffer, 0, count);
            remaining -= count;
        }
        if (content.read() != -1) {
            throw new IOException("File exceeds configured size limit");
        }
    }

    @Override
    public InputStream open(UUID fileId) throws IOException {
        Path file = resolve(fileId);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw new IOException("Regular file required");
        }
        return Files.newInputStream(file, NOFOLLOW_LINKS);
    }

    private Path resolve(UUID id) throws IOException {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) {
            throw new IOException("Storage directory unavailable");
        }
        return root.resolve(id.toString());
    }
}
