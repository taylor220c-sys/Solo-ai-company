package local.agent.conversation.service;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("platform.conversation")
public record ConversationSettings(int maxBodyBytes, int maxTextCharacters, int maxReplyCharacters,
        int historyTurns, Duration heartbeat, Duration writeTimeout, int global, int perUser, Duration total) {
    public ConversationSettings {
        if (maxBodyBytes < 1 || maxBodyBytes == Integer.MAX_VALUE || maxTextCharacters < 1
                || maxReplyCharacters < 1 || historyTurns < 0 || global < 1 || perUser < 1
                || List.of(heartbeat, writeTimeout, total).stream()
                    .anyMatch(t -> t.toMillis() < 1 || t.toMillis() > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("Invalid platform.conversation limits");
        }
    }
}
