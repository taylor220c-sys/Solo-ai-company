package local.agent.platform;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import local.agent.platform.api.Result;
import local.agent.platform.service.AccountException;
import local.agent.platform.service.AccountService;
import local.agent.platform.service.AccountService.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;
import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class SecurityConfiguration {
    private static final Logger log = LoggerFactory.getLogger(SecurityConfiguration.class);
    private static final String LOGIN = "/api/v1/sessions";
    private static final RequestMatcher LOGIN_POST = pathPattern(POST, LOGIN);
    private static final RequestMatcher TOKEN = pathPattern(GET, "/api/v1/csrf-tokens/current");
    private static final RequestMatcher MANAGE = new OrRequestMatcher(
            pathPattern(GET, "/api/v1/knowledge-bases"), pathPattern(POST, "/api/v1/knowledge-bases"),
            pathPattern(PUT, "/api/v1/knowledge-bases/{id}/status"),
            pathPattern(POST, "/api/v1/knowledge-bases/{id}/rebuild"),
            pathPattern(GET, "/api/v1/knowledge-bases/{id}/documents"),
            pathPattern(POST, "/api/v1/knowledge-bases/{id}/documents"),
            pathPattern(POST, "/api/v1/knowledge-bases/{id}/documents/{docId}/retry"),
            pathPattern(DELETE, "/api/v1/knowledge-bases/{id}/documents/{docId}"),
            pathPattern(GET, "/api/v1/knowledge-bases/{id}/tasks"),
            pathPattern(GET, "/api/v1/agents"), pathPattern(POST, "/api/v1/agents"),
            pathPattern(GET, "/api/v1/agents/{id}"), pathPattern(PUT, "/api/v1/agents/{id}"),
            pathPattern(PUT, "/api/v1/agents/{id}/status"),
            pathPattern(GET, "/api/v1/users"), pathPattern(POST, "/api/v1/users"),
            pathPattern(PUT, "/api/v1/users/{id}/status"),
            pathPattern(GET, "/api/v1/model-providers"), pathPattern(POST, "/api/v1/model-providers"),
            pathPattern(PUT, "/api/v1/model-providers/{id}/credential"),
            pathPattern(PUT, "/api/v1/model-providers/{id}/status"),
            pathPattern(GET, "/api/v1/models"), pathPattern(POST, "/api/v1/models"),
            pathPattern(PUT, "/api/v1/models/{id}/status"),
            pathPattern(POST, "/api/v1/models/{id}/test-connection"));
    private static final RequestMatcher AFTER_PASSWORD_CHANGE = new OrRequestMatcher(MANAGE,
            pathPattern(GET, "/api/v1/agent-options"),
            pathPattern(GET, "/api/v1/conversations"), pathPattern(POST, "/api/v1/conversations"),
            pathPattern(GET, "/api/v1/conversations/{id}/turns"),
            pathPattern(GET, "/api/v1/conversations/{id}/turns/{requestId}"),
            pathPattern(POST, "/api/v1/conversations/{id}/turns"));
    private static final RequestMatcher PROTECTED = new OrRequestMatcher(AFTER_PASSWORD_CHANGE,
            pathPattern(GET, "/api/v1/sessions/current"), pathPattern(DELETE, "/api/v1/sessions/current"),
            pathPattern(POST, "/api/v1/users/current/change-password"));

    private final AccountService accounts;
    private final JsonMapper json;

    SecurityConfiguration(AccountService accounts, JsonMapper json) {
        this.accounts = accounts;
        this.json = json;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) {
        return http.authorizeHttpRequests(requests -> requests
                        .requestMatchers(GET, "/", "/index.html", "/assets/**", "/actuator/health").permitAll()
                        .requestMatchers(TOKEN).permitAll()
                        .requestMatchers(MANAGE).hasRole("ADMIN")
                        .requestMatchers(PROTECTED).authenticated()
                        .anyRequest().denyAll())
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.disable()) // DELETE /sessions/current handles logout.
                .authenticationManager(this::authenticate)
                .formLogin(form -> form.loginPage("/").loginProcessingUrl(LOGIN)
                        .successHandler((req, res, auth) ->
                                write(res, 200, Result.ok(((Session) auth.getPrincipal()).identity())))
                        .failureHandler((req, res, ex) ->
                                fail(res, ex.getCause() instanceof AccountException e ? e.code() : 1003)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> fail(res, PROTECTED.matches(req) ? 1002 : 1004))
                        .accessDeniedHandler((req, res, ex) -> fail(res, ex instanceof CsrfException ? 1006 : 1004)))
                .addFilterAfter(new SessionCheck(), CsrfFilter.class)
                .build();
    }

    private Authentication authenticate(Authentication request) {
        try {
            Session session = accounts.login(request.getName(), (String) request.getCredentials());
            var role = new SimpleGrantedAuthority("ROLE_" + session.identity().role());
            return UsernamePasswordAuthenticationToken.authenticated(session, null, List.of(role));
        } catch (AccountException failure) {
            throw new BadCredentialsException(failure.getMessage(), failure);
        } catch (RuntimeException failure) {
            log.error("Authentication failed ({})", failure.getClass().getSimpleName());
            throw new BadCredentialsException("登录暂不可用", new AccountException(1099));
        }
    }

    private final class SessionCheck extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            boolean login = LOGIN_POST.matches(request);
            boolean tokenRequest = TOKEN.matches(request);
            if (login || tokenRequest || PROTECTED.matches(request)) {
                if (!request.getMethod().equals("GET") && request.getHeader("X-CSRF-TOKEN") == null) {
                    fail(response, 1006);
                    return;
                }
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                if (auth != null && auth.getPrincipal() instanceof Session session) {
                    boolean valid;
                    try {
                        valid = accounts.isCurrent(session);
                    } catch (RuntimeException failure) {
                        log.error("Session check failed ({})", failure.getClass().getSimpleName());
                        fail(response, 1099);
                        return;
                    }
                    if (!valid) {
                        new SecurityContextLogoutHandler().logout(request, response, auth);
                        if (tokenRequest) {
                            // The deferred CSRF token will now belong to a fresh anonymous session.
                            chain.doFilter(request, response);
                        } else {
                            fail(response, 1002);
                        }
                        return;
                    }
                    if (login) {
                        fail(response, 1010);
                        return;
                    }
                    if (AFTER_PASSWORD_CHANGE.matches(request) && session.identity().mustChangePassword()) {
                        fail(response, 1005);
                        return;
                    }
                }
                if (login && !validForm(request)) {
                    fail(response, 1000);
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }

    private static boolean validForm(HttpServletRequest request) {
        return request.getQueryString() == null && request.getContentType() != null
                && MediaType.APPLICATION_FORM_URLENCODED_VALUE.equalsIgnoreCase(
                        request.getContentType().split(";", 2)[0].trim())
                && request.getParameterMap().keySet().equals(Set.of("username", "password"))
                && request.getParameterValues("username").length == 1
                && request.getParameterValues("password").length == 1
                && request.getParameter("username").equals(request.getParameter("username").trim());
    }

    private void fail(HttpServletResponse response, int code) throws IOException {
        var problem = new AccountException(code);
        write(response, problem.status(), Result.error(problem.code(), problem.getMessage()));
    }

    private void write(HttpServletResponse response, int status, Result<?> result) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), result);
    }
}
