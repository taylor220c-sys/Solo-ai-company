package local.agent.platform.api;

import java.util.UUID;

public record UserIdentity(UUID id, String username, String role, boolean mustChangePassword) {
    public boolean owns(UUID ownerId) {
        return id.equals(ownerId);
    }
}
