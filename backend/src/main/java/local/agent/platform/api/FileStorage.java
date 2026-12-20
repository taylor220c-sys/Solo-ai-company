package local.agent.platform.api;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/** The owning module authorizes access and keeps the file ID. Callers close both streams. */
public interface FileStorage {

    UUID store(InputStream content) throws IOException;

    void writeNew(UUID id, InputStream content) throws IOException;

    InputStream open(UUID fileId) throws IOException;
}
