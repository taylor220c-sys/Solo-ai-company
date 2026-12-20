package local.agent.platform.api;

@FunctionalInterface
public interface CurrentUser {
    UserIdentity current();

    default java.util.Optional<UserIdentity> active() {
        return java.util.Optional.of(current());
    }
}
