package local.agent.model.api;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;

/** One model invocation, under the calling user's authorization and remaining time budget. */
public interface ModelGateway {
    record ChatLimits(int maxItems, int maxCharacters) {}
    record EmbeddingLimits(int maxItems, int maxCharacters, boolean available) {}
    interface EmbeddingCall {
        Vectors execute();
        void cancel();
    }
    record Message(String role, String text) {}
    record Usage(Long inputTokens, Long outputTokens) {}
    record Reply(String text, Usage usage) {}
    record Chunk(String text, boolean finished, Usage usage) {}
    record Vectors(List<float[]> values, Usage usage) {}

    /** Validate the configured chat target locally, without making a provider request. */
    ChatLimits checkChatModel(UUID modelId);
    EmbeddingLimits checkEmbeddingModel(UUID modelId);
    EmbeddingCall prepareEmbedding(UUID modelId, List<String> texts, Duration remaining);
    Reply chat(UUID modelId, List<Message> messages, Duration remaining);
    Flow.Publisher<Chunk> stream(UUID modelId, List<Message> messages, Duration remaining);
    Vectors embed(UUID modelId, List<String> texts, Duration remaining);
}
