package local.agent.knowledge.service;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("platform.knowledge")
public record KnowledgeSettings(int maxBodyBytes, int maxFileBytes, int maxChunks, int splitChars, int lookback,
        int batchSize, int capacity, int workers, Duration capacityPoll, Duration importTimeout, Duration rebuildTimeout,
        int cleanupBatch, int topK, double minScore) {
    public KnowledgeSettings {
        if (maxBodyBytes < 1 || maxBodyBytes == Integer.MAX_VALUE || maxFileBytes < 1
                || maxFileBytes == Integer.MAX_VALUE || maxChunks < 1 || splitChars < 1 || lookback < 0
                || batchSize < 1 || capacity < 1 || workers < 1 || workers > capacity || cleanupBatch < 1
                || topK < 1 || !Double.isFinite(minScore) || minScore < -1 || minScore >= 1
                || List.of(capacityPoll, importTimeout, rebuildTimeout).stream()
                        .anyMatch(d -> d.toMillis() < 1 || d.toMillis() > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("Invalid platform.knowledge limits");
        }
    }
}
