package local.agent.agent.api;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;

public interface AgentGateway {
    record Option(UUID id, String name, long revision) {}
    record Pair(String userText, String assistantText) {}
    record Source(int number, String documentName, int chunkNo) {}
    record Chunk(String text, boolean finished, List<Source> sources) {
        public Chunk(String text, boolean finished) { this(text, finished, List.of()); }
    }

    Option check(UUID agentId, long revision);

    /** Successful pairs come newest first. Subscribe once under the caller's remaining budget. */
    Flow.Publisher<Chunk> stream(UUID turnId, UUID agentId, long revision, List<Pair> history,
            String text, Duration remaining);
}
