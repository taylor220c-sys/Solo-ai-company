package local.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManagerFactory;
import local.agent.platform.service.AccountException;
import local.agent.platform.service.AccountService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class ApplicationIntegrationTest {

    private static final String RUNTIME_PASSWORD = UUID.randomUUID().toString();

    // Testcontainers 2.0.5 treats a tag before @sha256 as part of the repository name.
    @Container
    static final PostgreSQLContainer DATABASE = new PostgreSQLContainer(
            "pgvector/pgvector@sha256:63e9cea029fb69c2afb405eadc3e39e40d0619028d7745d203c04fd3352d3f2d")
            .withDatabaseName("app")
            .withUsername("db_owner")
            .withPassword(UUID.randomUUID().toString())
            .withEnv("APP_DB_PASSWORD", RUNTIME_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(Path.of("../deploy/init-runtime.sh").toAbsolutePath().normalize(), 0755),
                    "/docker-entrypoint-initdb.d/init-runtime.sh");

    private static void migrateTwice(String jdbcUrl) throws SQLException {
        for (int attempt = 0; attempt < 2; attempt++) {
            Application.main(new String[] {
                    "--spring.profiles.active=migrate", "--spring.datasource.url=" + jdbcUrl,
                    "--spring.datasource.username=" + DATABASE.getUsername(),
                    "--spring.datasource.password=" + DATABASE.getPassword()
            });
        }
        try (var connection = DriverManager.getConnection(jdbcUrl,
                DATABASE.getUsername(), DATABASE.getPassword());
                var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
            try (var migrated = statement.executeQuery(
                    "SELECT count(*) FROM flyway_schema_history WHERE version = '2' AND success")) {
                assertThat(migrated.next()).isTrue();
                assertThat(migrated.getInt(1)).isEqualTo(1);
            }
        }
    }

    private static ConfigurableApplicationContext runtime(String url) {
        return SpringApplication.run(Application.class, "--server.port=0", "--spring.datasource.url=" + url,
                "--spring.profiles.active=default", "--spring.datasource.username=app_runtime",
                "--spring.datasource.password=" + RUNTIME_PASSWORD,
                "--platform.auth.max-failures=3", "--platform.auth.cooldown=3s");
    }

    @Test
    void migrateTwiceThenServeWithRestrictedCredentials() throws Exception {
        migrateTwice(DATABASE.getJdbcUrl());
        try (var app = runtime(DATABASE.getJdbcUrl()); var client = HttpClient.newHttpClient()) {
            assertThat(app.getBean(EntityManagerFactory.class).isOpen()).isTrue();
            assertThat(app.getBeansOfType(UserDetailsService.class)).isEmpty();
            var db = app.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SHOW server_version_num", Integer.class)).isEqualTo(180007);
            assertThat(db.queryForObject(
                    "SELECT extversion FROM pg_extension WHERE extname = 'vector'", String.class)).isEqualTo("1.0.0");
            assertThat(db.queryForObject("SELECT '[0,0]'::vector <-> '[3,4]'::vector", Double.class)).isEqualTo(5.0);
            assertThat(db.queryForObject("SELECT current_user", String.class)).isEqualTo("app_runtime");
            assertThat(db.queryForObject("""
                    SELECT rolsuper OR rolcreatedb OR rolcreaterole
                        OR has_schema_privilege('public', 'CREATE')
                        OR has_table_privilege('flyway_schema_history', 'INSERT, UPDATE, DELETE, TRUNCATE')
                    FROM pg_roles WHERE rolname = current_user
                    """, Boolean.class)).isFalse();
            assertThat(db.queryForObject("SELECT count(*) FROM platform_user", Integer.class)).isZero();
            for (String sql : List.of(
                    "INSERT INTO platform_user (role) VALUES ('ADMIN')",
                    "UPDATE platform_user SET role = 'ADMIN' WHERE username = 'test'",
                    "DELETE FROM platform_user WHERE username = 'test'",
                    "UPDATE flyway_schema_history SET success = false WHERE version = '1'")) {
                assertThatThrownBy(() -> db.update(sql)).rootCause()
                        .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            }

            var base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            var health = get(client, base + "/actuator/health");
            assertThat(health.statusCode()).isEqualTo(200);
            JSONAssert.assertEquals("""
                    {"groups":["liveness","readiness"],"status":"UP"}
                    """, health.body(), JSONCompareMode.STRICT);
            assertThat(get(client, base + "/").body()).contains("test-index");
            assertThat(get(client, base + "/assets/probe.txt").body()).contains("test-asset");
            assertThat(get(client, base + "/assets/missing.js").statusCode()).isEqualTo(404);
            for (var path : new String[] {"/actuator", "/actuator/env", "/actuator/health/liveness",
                    "/actuator/health/readiness", "/api/v1/probe", "/login"}) {
                assertThat(get(client, base + path).statusCode()).as(path).isEqualTo(403);
            }
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void upgradeFromV1AndEnforceAccountBoundaries(CapturedOutput output) throws Exception {
        // Use an independent database so this test cannot affect the empty-installation checks.
        try (var connection = DriverManager.getConnection(DATABASE.getJdbcUrl(),
                DATABASE.getUsername(), DATABASE.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE platform_upgrade");
        }
        String url = DATABASE.getJdbcUrl().replace("/app", "/platform_upgrade");
        Flyway.configure().dataSource(url, DATABASE.getUsername(), DATABASE.getPassword())
                .target("1").load().migrate();
        migrateTwice(url);

        var secrets = new AccountBrowser.Secrets();
        String initial = secrets.password();
        String permanent = secrets.password();
        try (var owner = SpringApplication.run(Application.class, "--spring.profiles.active=accounts",
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + DATABASE.getUsername(),
                "--spring.datasource.password=" + DATABASE.getPassword()); var client = HttpClient.newHttpClient()) {
            var accounts = owner.getBean(AccountService.class);
            var db = owner.getBean(JdbcTemplate.class);
            assertThat(race(() -> initialize(accounts, "owner1", initial),
                    () -> initialize(accounts, "owner2", initial))).containsExactlyInAnyOrder(0, 1008);
            String name = db.queryForObject("SELECT username FROM platform_user", String.class);
            var hash = db.queryForObject("SELECT password_hash FROM platform_user", String.class);
            assertThat(hash.startsWith("pbkdf2-sha256-v1$") && !hash.contains(initial)).isTrue();

            AccountBrowser admin;
            try (var app = runtime(url)) {
                admin = new AccountBrowser(client, app, secrets);
                verifyAdminLogin(admin, name, initial, permanent);
                var alice = new AccountBrowser(client, app, secrets);
                var second = new AccountBrowser(client, app, secrets);
                var bob = new AccountBrowser(client, app, secrets);
                String firstPassword = secrets.password();
                String nextPassword = secrets.password();
                String bobPassword = secrets.password();
                String aliceId = create(admin, "Alice", firstPassword);
                String bobId = create(admin, "Bob", bobPassword);
                verifyList(admin, aliceId, bobId);
                verifyConcurrentChange(alice, second, firstPassword, nextPassword);
                verifyPermissions(admin, alice, second, aliceId, bobId, nextPassword, db);
                verifyExpiryAndReset(admin, bob, bobId, bobPassword, accounts, db, secrets);
                verifyCooldown(alice, nextPassword);
                admin.get("/sessions/current").ok();
            }
            try (var restarted = runtime(url)) {
                admin.connect(restarted);
                admin.get("/sessions/current").expect(401, 1002);
                assertThat(admin.signIn(name, permanent).get("mustChangePassword").booleanValue()).isFalse();
            }
        }
        secrets.check(output.getAll());
        assertThat(output.getAll().contains(DATABASE.getPassword()) || output.getAll().contains(RUNTIME_PASSWORD))
                .as("no database credentials in logs").isFalse();
    }

    private static int initialize(AccountService accounts, String name, String initial) {
        try {
            accounts.initializeAdmin(name, initial);
            return 0;
        } catch (AccountException error) {
            return error.code();
        }
    }

    private static <T> List<T> race(Callable<T> left, Callable<T> right) throws Exception {
        var start = new CyclicBarrier(2);
        var other = new FutureTask<>(() -> {
            start.await(10, TimeUnit.SECONDS);
            return right.call();
        });
        Thread.startVirtualThread(other);
        start.await(10, TimeUnit.SECONDS);
        return List.of(left.call(), other.get(30, TimeUnit.SECONDS));
    }

    private static void verifyAdminLogin(AccountBrowser admin, String name, String initial, String permanent)
            throws Exception {
        admin.get("/sessions/current").expect(401, 1002);
        admin.login(name, initial).expect(403, 1006);
        admin.refreshToken();
        admin.loginForm("username=owner&password=x&role=ADMIN").expect(400, 1000);
        JsonNode identity = admin.login(name, initial).ok();
        assertThat(identity.propertyNames()).containsExactlyInAnyOrder("id", "username", "role", "mustChangePassword");
        assertThat(identity.get("role").stringValue()).isEqualTo("ADMIN");
        assertThat(identity.get("mustChangePassword").booleanValue()).isTrue();
        admin.logout().expect(403, 1006); // The token collected before login is invalid now.
        admin.refreshToken();
        admin.get("/users").expect(403, 1005);
        admin.change("wrong", permanent).expect(400, 1001);
        admin.change(initial, initial).expect(400, 1000);
        admin.change(initial, "short").expect(400, 1000);
        assertThat(admin.change(initial, permanent).ok().isNull()).isTrue();
        admin.get("/sessions/current").expect(401, 1002);
        assertThat(admin.signIn(name, permanent).get("mustChangePassword").booleanValue()).isFalse();
        admin.login(name, permanent).expect(409, 1010);
        admin.status(identity.get("id").stringValue(), false).expect(403, 1004);
        admin.status(UUID.randomUUID().toString(), false).expect(404, 1007);
        admin.post("/users", Map.of("username", "other", "initialPassword", initial, "role", "ADMIN"))
                .expect(400, 1000);
        assertThat(admin.get("/users").ok().get("list").isEmpty()).isTrue();
    }

    private static String create(AccountBrowser admin, String name, String password) throws Exception {
        var input = Map.of("username", name, "initialPassword", password);
        var item = admin.post("/users", input).expect(201, 200);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder(
                "id", "username", "role", "enabled", "mustChangePassword", "createdAt");
        assertThat(item.get("username").stringValue()).isEqualTo(name.toLowerCase(java.util.Locale.ROOT));
        assertThat(item.get("role").stringValue()).isEqualTo("USER");
        assertThat(item.get("enabled").booleanValue()).isTrue();
        assertThat(item.get("mustChangePassword").booleanValue()).isTrue();
        admin.post("/users", Map.of("username", item.get("username").stringValue(), "initialPassword", password))
                .expect(409, 1008);
        return item.get("id").stringValue();
    }

    private static void verifyList(AccountBrowser admin, String aliceId, String bobId) throws Exception {
        var page = admin.get("/users").ok();
        assertThat(page.get("total").intValue()).isEqualTo(2);
        assertThat(page.get("page").intValue()).isEqualTo(1);
        assertThat(page.get("pageSize").intValue()).isEqualTo(20);
        assertThat(page.get("list").get(0).get("id").stringValue()).isEqualTo(bobId);
        var next = admin.get("/users?page=2&pageSize=1").ok();
        assertThat(next.get("list").size()).isEqualTo(1);
        assertThat(next.get("list").get(0).get("id").stringValue()).isEqualTo(aliceId);
        admin.get("/users?page=0").expect(400, 1000);
        admin.get("/users?pageSize=101").expect(400, 1000);
        admin.get("/users?page=2147483647").expect(400, 1000);
        admin.status(aliceId, "false").expect(400, 1000);
    }

    private static void verifyConcurrentChange(AccountBrowser alice, AccountBrowser second,
            String initial, String next) throws Exception {
        alice.signIn("alice", initial);
        second.signIn("ALICE", initial);
        var changes = race(() -> alice.change(initial, next), () -> second.change(initial, next));
        assertThat(changes.stream().filter(r -> r.status() == 200).count()).isEqualTo(1);
        for (var reply : changes) {
            if (reply.status() == 200) reply.ok();
            else if (reply.status() == 401) reply.expect(401, 1002);
            else reply.expect(409, 1009);
        }
        alice.get("/sessions/current").expect(401, 1002);
        second.get("/sessions/current").expect(401, 1002);
    }

    private static void verifyPermissions(AccountBrowser admin, AccountBrowser alice, AccountBrowser second,
            String aliceId, String bobId, String password, JdbcTemplate db) throws Exception {
        alice.signIn("alice", password);
        second.signIn("alice", password);
        alice.get("/users").expect(403, 1004);
        alice.status(bobId, false).expect(403, 1004);
        alice.status(UUID.randomUUID().toString(), false).expect(403, 1004);
        assertThat(db.queryForObject("SELECT enabled AND version = 0 FROM platform_user WHERE id = ?",
                Boolean.class, UUID.fromString(bobId))).isTrue();
        assertThat(alice.logout().ok().isNull()).isTrue();
        alice.get("/sessions/current").expect(401, 1002);
        second.get("/sessions/current").ok();
        admin.status(aliceId, true).ok();
        second.get("/sessions/current").ok(); // An idempotent request must not revoke a session.
        assertThat(admin.status(aliceId, false).ok().get("enabled").booleanValue()).isFalse();
        assertThat(admin.status(aliceId, true).ok().get("enabled").booleanValue()).isTrue();
        second.get("/sessions/current").expect(401, 1002);
    }

    private static void verifyExpiryAndReset(AccountBrowser admin, AccountBrowser bob, String bobId, String password,
            AccountService accounts, JdbcTemplate db, AccountBrowser.Secrets secrets) throws Exception {
        bob.signIn("bob", password);
        db.update("UPDATE platform_user SET temporary_until = now() - interval '1 second' WHERE id = ?",
                UUID.fromString(bobId));
        bob.get("/sessions/current").expect(401, 1002);
        bob.refreshToken();
        bob.login("bob", password).expect(401, 1003);
        admin.status(bobId, false).ok();
        String reset = secrets.password();
        accounts.resetPassword("bob", reset);
        bob.login("bob", reset).expect(401, 1003);
        admin.status(bobId, true).ok();
        assertThat(bob.signIn("bob", reset).get("mustChangePassword").booleanValue()).isTrue();
        String replacement = secrets.password();
        accounts.resetPassword("bob", replacement);
        bob.get("/sessions/current").expect(401, 1002);
        bob.refreshToken();
        bob.login("bob", reset).expect(401, 1003);
        assertThat(bob.signIn("bob", replacement).get("id").stringValue()).isEqualTo(bobId);
    }

    private static void verifyCooldown(AccountBrowser alice, String password) throws Exception {
        alice.refreshToken();
        String wrong = UUID.randomUUID().toString();
        var unknown = alice.login("unknown", wrong);
        unknown.expect(401, 1003);
        for (int attempt = 0; attempt < 3; attempt++) {
            var failure = alice.login("alice", wrong);
            failure.expect(401, 1003);
            assertThat(failure.result()).isEqualTo(unknown.result());
        }
        alice.login("ALICE", password).expect(429, 1011);
        Thread.sleep(Duration.ofSeconds(3));
        alice.signIn("alice", password);
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
