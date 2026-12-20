package local.agent.platform.service;

import local.agent.platform.api.CurrentUser;
import local.agent.platform.api.UserIdentity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
class CurrentUserService implements CurrentUser {
    private final AccountService accounts;

    CurrentUserService(AccountService accounts) {
        this.accounts = accounts;
    }

    @Override
    public UserIdentity current() {
        return active().orElseThrow(() -> new AccountException(1002));
    }

    @Override
    public java.util.Optional<UserIdentity> active() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof AccountService.Session session)
                || !accounts.isCurrent(session)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(session.identity());
    }
}
