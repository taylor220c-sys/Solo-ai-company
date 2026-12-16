package local.agent.platform.controller;

import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import local.agent.platform.api.Result;
import local.agent.platform.api.UserIdentity;
import local.agent.platform.service.AccountException;
import local.agent.platform.service.AccountService;
import local.agent.platform.service.AccountService.PageResult;
import local.agent.platform.service.AccountService.Session;
import local.agent.platform.service.AccountService.UserRow;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
class AccountController {
    private final AccountService accounts;
    private final SecurityContextLogoutHandler logout = new SecurityContextLogoutHandler();

    AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/csrf-tokens/current")
    Result<Map<String, String>> token(CsrfToken token) {
        return Result.ok(Map.of("token", token.getToken()));
    }

    @GetMapping("/sessions/current")
    Result<UserIdentity> current(@AuthenticationPrincipal Session session) {
        return Result.ok(session.identity());
    }

    @DeleteMapping("/sessions/current")
    Result<Void> signOut(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        logout.logout(request, response, authentication);
        return Result.ok(null);
    }

    @PostMapping("/users/current/change-password")
    Result<Void> changePassword(@AuthenticationPrincipal Session session, @RequestBody JsonNode body,
            HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        requirePair(body, "currentPassword", "newPassword");
        accounts.changePassword(session, body.get("currentPassword").stringValue(), body.get("newPassword").stringValue());
        return signOut(request, response, authentication);
    }

    @GetMapping("/users")
    Result<PageResult<UserRow>> list(@AuthenticationPrincipal Session session,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(accounts.list(session, page, pageSize));
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    Result<UserRow> create(@AuthenticationPrincipal Session session, @RequestBody JsonNode body) {
        requirePair(body, "username", "initialPassword");
        return Result.ok(accounts.create(session, body.get("username").stringValue(),
                body.get("initialPassword").stringValue()));
    }

    @PutMapping("/users/{id}/status")
    Result<UserRow> status(@AuthenticationPrincipal Session session, @PathVariable UUID id,
            @RequestBody JsonNode body) {
        if (body.size() != 1 || !body.path("enabled").isBoolean()) {
            throw new AccountException(1000);
        }
        return Result.ok(accounts.setEnabled(session, id, body.get("enabled").booleanValue()));
    }

    private static void requirePair(JsonNode body, String first, String second) {
        if (body.size() != 2 || !body.path(first).isString() || !body.path(second).isString()) {
            throw new AccountException(1000);
        }
    }
}
