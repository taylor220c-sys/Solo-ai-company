package local.agent.platform.service;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("platform.auth")
public record AuthSettings(Duration temporaryLifetime, int iterations, int maxConcurrent,
        int maxFailures, Duration cooldown, int maxTracked) {

    public static final int MIN_ITERATIONS = 600_000;

    public AuthSettings {
        if (!temporaryLifetime.isPositive() || iterations < MIN_ITERATIONS || maxConcurrent < 1
                || maxFailures < 1 || !cooldown.isPositive() || maxTracked < 1) {
            throw new IllegalArgumentException("Invalid platform.auth settings");
        }
    }
}
