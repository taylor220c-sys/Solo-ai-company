package local.agent.platform.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import local.agent.platform.api.FileStorage;
import local.agent.platform.api.UserIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LocalFileServiceTest {

    @TempDir Path root;

    @Test
    void storesAtTheByteLimitWithoutExposingAnOriginalPath() throws IOException {
        byte[] bytes = new byte[8193];
        bytes[8192] = 42;
        var storage = new LocalFileService(root.toString(), bytes.length);
        UUID id = storage.store(new ByteArrayInputStream(bytes));
        assertThat(root).isDirectoryContaining(path -> path.getFileName().toString().equals(id.toString()));
        try (var input = storage.open(id)) {
            assertThat(input.readAllBytes()).isEqualTo(bytes);
        }
    }

    @Test
    void aCollisionPreservesBothCompletedAndInProgressWrites() throws IOException {
        var storage = new LocalFileService(root.toString(), 8);
        UUID id = UUID.randomUUID();
        Path existing = Files.writeString(root.resolve(id.toString()), "saved");
        assertThatIOException().isThrownBy(() -> storage.writeNew(id, InputStream.nullInputStream()));
        assertThat(Files.readString(existing)).isEqualTo("saved");

        Path staging = root.resolve(id + ".part");
        assertThat(staging).doesNotExist();
        Files.writeString(staging, "busy");
        assertThatIOException().isThrownBy(() -> storage.writeNew(id, InputStream.nullInputStream()));
        assertThat(Files.readString(staging)).isEqualTo("busy");
    }

    @Test
    void removesPartialWritesOnOverflowAndInputFailure() {
        var storage = new LocalFileService(root.toString(), 3);
        var oversized = new ByteArrayInputStream(new byte[9]);
        assertThatIOException().isThrownBy(() -> storage.store(oversized));
        assertThat(oversized.available()).isEqualTo(5);
        assertThat(root).isEmptyDirectory();

        var interrupted = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("interrupted");
            }
        };
        assertThatIOException().isThrownBy(() -> storage.store(interrupted)).withMessage("interrupted");
        assertThat(root).isEmptyDirectory();
    }

    @Test
    void refusesInvalidRootsAndNonRegularFiles() throws IOException {
        assertThatIllegalArgumentException().isThrownBy(() -> new LocalFileService(" ", 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new LocalFileService(root.toString(), 0));
        var storage = new LocalFileService(root.toString(), 8);
        UUID id = UUID.randomUUID();
        assertThatIOException().isThrownBy(() -> storage.open(id));
        Files.createDirectory(root.resolve(id.toString()));
        assertThatIOException().isThrownBy(() -> storage.open(id));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void refusesSymbolicLinksForBothStorageDirectoryAndFile() throws IOException {
        var directory = Files.createDirectory(root.resolve("storage"));
        var storage = new LocalFileService(directory.toString(), 8);
        var target = Files.writeString(root.resolve("outside"), "private");
        var id = UUID.randomUUID();
        Files.createSymbolicLink(directory.resolve(id.toString()), target);
        assertThatIOException().isThrownBy(() -> storage.open(id));
        assertThatIOException().isThrownBy(() -> storage.writeNew(id, InputStream.nullInputStream()));
        assertThat(Files.readString(target)).isEqualTo("private");

        var alias = Files.createSymbolicLink(root.resolve("alias"), directory);
        var redirected = new LocalFileService(alias.toString(), 8);
        var saved = storage.store(InputStream.nullInputStream());
        assertThatIOException().isThrownBy(() -> redirected.open(saved));
        assertThatIOException().isThrownBy(() -> redirected.store(InputStream.nullInputStream()));
    }

    @Test
    void privateAttachmentChecksTheOwnerBeforeAnyFileAccess() throws IOException {
        var owner = new UserIdentity(UUID.randomUUID(), "alice", "USER", false);
        var other = new UserIdentity(UUID.randomUUID(), "bob", "USER", false);
        var admin = new UserIdentity(UUID.randomUUID(), "admin", "ADMIN", false);
        var storage = new LocalFileService(root.toString(), 8) {
            int opened;

            @Override
            public InputStream open(UUID id) throws IOException {
                opened++;
                return super.open(id);
            }
        };
        var attachment = new PrivateAttachment(owner.id(), storage.store(new ByteArrayInputStream(new byte[] {42})));
        for (var user : new UserIdentity[] {other, admin}) {
            assertThatIOException().isThrownBy(() -> attachment.open(user, storage))
                    .isInstanceOf(AccessDeniedException.class);
        }
        assertThat(storage.opened).isZero();
        try (var input = attachment.open(owner, storage)) {
            assertThat(input.read()).isEqualTo(42);
        }
        assertThat(storage.opened).isOne();
    }

    private record PrivateAttachment(UUID ownerId, UUID fileId) {
        InputStream open(UserIdentity user, FileStorage storage) throws IOException {
            if (!user.owns(ownerId)) {
                throw new AccessDeniedException("Private attachment");
            }
            return storage.open(fileId);
        }
    }
}
