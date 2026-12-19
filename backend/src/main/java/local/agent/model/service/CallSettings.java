package local.agent.model.service;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("platform.model.calls")
public record CallSettings(int global, int perProvider, int perUser, Duration connect, Duration response,
        Duration idle, Duration attempt, Duration total, int maxAttempts, Duration backoff,
        int maxItems, int maxCharacters, int maxResponseBytes) {
    public CallSettings {
        if (global < 1 || perProvider < 1 || perUser < 1 || maxAttempts < 1 || maxAttempts > 3
                || maxItems < 1 || maxCharacters < 1 || maxResponseBytes < 1
                || List.of(connect, response, idle, attempt, total, backoff).stream()
                        .anyMatch(d -> d.toMillis() < 1 || d.toMillis() > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("Invalid platform.model.calls limits");
        }
    }
}
