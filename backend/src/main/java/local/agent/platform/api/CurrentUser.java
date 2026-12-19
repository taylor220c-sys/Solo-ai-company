package local.agent.platform.api;

@FunctionalInterface
public interface CurrentUser {
    UserIdentity current();
}
