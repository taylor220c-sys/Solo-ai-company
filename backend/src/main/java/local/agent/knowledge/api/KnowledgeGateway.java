package local.agent.knowledge.api;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

public interface KnowledgeGateway {
    void check(UUID baseId, UUID spaceId);
    Search prepareSearch(UUID baseId, UUID spaceId, String question, Duration remaining);
    void verify(UUID baseId, UUID spaceId, Result result);

    interface Search {
        Result execute();
        void cancel();
    }

    record Result(long version, List<Hit> hits) {
        public Result { hits = List.copyOf(hits); }
    }
    record Hit(UUID documentId, UUID chunkId, String documentName, int chunkNo, String text) {}
}
