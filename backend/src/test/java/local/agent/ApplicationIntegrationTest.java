package local.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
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
import local.agent.model.api.ModelException;
import local.agent.model.service.ModelConfigService;
import local.agent.platform.service.AccountException;
import local.agent.platform.service.AccountService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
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
            try (var migrated = statement.executeQuery(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '3' AND success")) {
                assertThat(migrated.next()).isTrue();
                assertThat(migrated.getInt(1)).isEqualTo(1);
            }
            try (var migrated = statement.executeQuery(
                    "SELECT count(*) FROM flyway_schema_history WHERE version = '4' AND success")) {
                assertThat(migrated.next()).isTrue();
                assertThat(migrated.getInt(1)).isEqualTo(1);
            }
            try (var migrated = statement.executeQuery(
                    "SELECT count(*) FROM flyway_schema_history WHERE version = '5' AND success")) {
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
                    "UPDATE flyway_schema_history SET success = false WHERE version = '1'",
                    "UPDATE model_provider SET base_url = 'https://example.invalid' WHERE name = 'test'",
                    "UPDATE model_config SET provider_id = gen_random_uuid() WHERE remote_model = 'test'",
                    "UPDATE model_call SET owner_id = gen_random_uuid() WHERE attempt = 1",
                    "DELETE FROM model_call WHERE attempt = 1",
                    "DELETE FROM agent_config WHERE name = 'test'",
                    "UPDATE agent_run SET system_prompt = 'x' WHERE status = 'RUNNING'",
                    "UPDATE agent_run SET knowledge_space_id = NULL WHERE status = 'RUNNING'",
                    "UPDATE knowledge_document SET file_id = gen_random_uuid() WHERE state = 'READY'",
                    "UPDATE knowledge_task SET owner_id = gen_random_uuid() WHERE status = 'RUNNING'",
                    "UPDATE knowledge_chunk SET content = 'x' WHERE ordinal = 1",
                    "DELETE FROM knowledge_document WHERE state = 'DELETED'",
                    "UPDATE conversation_session SET owner_id = gen_random_uuid() WHERE last_turn_no = 0",
                    "UPDATE conversation_turn SET user_text = 'x' WHERE turn_no = 1",
                    "DELETE FROM conversation_turn WHERE turn_no = 1")) {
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

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void upgradeFromV2AndManageModels(@TempDir Path temp, CapturedOutput output) throws Exception {
        var secrets = new AccountBrowser.Secrets();
        String initial = secrets.password();
        String permanent = secrets.password();
        String url = DATABASE.getJdbcUrl().replace("/app", "/model_upgrade");
        UUID owner = UUID.randomUUID();
        try (var connection = DriverManager.getConnection(DATABASE.getJdbcUrl(),
                DATABASE.getUsername(), DATABASE.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE model_upgrade");
        }
        Flyway.configure().dataSource(url, DATABASE.getUsername(), DATABASE.getPassword())
                .target("2").load().migrate();
        // Seed an actual V2 administrator before the V3 migration, including the V2 password format.
        try (var connection = DriverManager.getConnection(url, DATABASE.getUsername(), DATABASE.getPassword());
                var statement = connection.prepareStatement("""
                    INSERT INTO platform_user (id, username, role, password_hash, temporary_until)
                    VALUES (?, 'owner', 'ADMIN', ?, now() + interval '1 day')
                    """)) {
            var encoder = new Pbkdf2PasswordEncoder("", 16, 600_000,
                    Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
            statement.setObject(1, owner);
            statement.setString(2, "pbkdf2-sha256-v1$600000$" + encoder.encode(initial));
            statement.executeUpdate();
        }
        migrateTwice(url);
        Path key = Files.write(temp.resolve("master"), new SecureRandom().generateSeed(32));
        UUID interrupted = UUID.randomUUID();
        try (var endpoint = new ModelTestEndpoint(secrets.apiKey()); var client = HttpClient.newHttpClient()) {
            String[] args = {"--server.port=0", "--spring.datasource.url=" + url,
                    "--spring.datasource.username=app_runtime", "--spring.datasource.password=" + RUNTIME_PASSWORD,
                    "--platform.model.allowed-urls=" + endpoint.baseUrl() + ",https://example.invalid/v1",
                    "--platform.model.allow-loopback=true", "--platform.model.key-file=" + key,
                    "--platform.model.calls.backoff=10ms"};
            try (var app = SpringApplication.run(Application.class, args)) {
                var db = app.getBean(JdbcTemplate.class);
                endpoint.observe(db);
                var admin = new AccountBrowser(client, app, secrets);
                admin.get("/model-providers").expect(401, 1002);
                admin.post("/model-providers", Map.of()).expect(403, 1006);
                assertThat(admin.signIn("owner", initial).get("id").stringValue()).isEqualTo(owner.toString());
                admin.get("/model-providers").expect(403, 1005);
                admin.post("/models", Map.of()).expect(403, 1005);
                admin.change(initial, permanent).ok();
                admin.signIn("owner", permanent);
                var another = new AccountBrowser(client, app, secrets);
                another.signIn("owner", permanent);
                verifyCredentials(admin, another, app.getBean(ModelConfigService.class), db, secrets, key);

                String password = secrets.password();
                create(admin, "reader", password);
                var user = new AccountBrowser(client, app, secrets);
                user.signIn("reader", password);
                String next = secrets.password();
                user.change(password, next).ok();
                user.signIn("reader", next);
                UUID model = verifyModelActions(admin, user, db, owner, endpoint);
                db.update("""
                        INSERT INTO model_call (id, request_id, attempt, owner_id, model_id, provider_version,
                            model_version, streaming, status)
                        VALUES (?, ?, 1, ?, ?, 2, 2, false, 'RUNNING')
                        """, interrupted, UUID.randomUUID(), owner, model);
            }
            try (var restarted = SpringApplication.run(Application.class, args)) {
                var db = restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("""
                        SELECT status = 'INTERRUPTED' AND remote_unknown AND finished_at IS NOT NULL
                        FROM model_call WHERE id = ?
                        """, Boolean.class, interrupted)).isTrue();
                assertThat(db.queryForObject("SELECT count(*) FROM model_call WHERE status = 'SUCCEEDED'",
                        Integer.class)).isEqualTo(2);
                endpoint.assertComplete();
            }
        }
        secrets.check(output.getAll());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void upgradeFromV3ThenStreamPrivateConversations(CapturedOutput output) throws Exception {
        var credentials = new AccountBrowser.Secrets();
        var password = credentials.password();
        var url = DATABASE.getJdbcUrl().replace("/app", "/conversation_upgrade");
        var owner = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        new JdbcTemplate(owner).execute("CREATE DATABASE conversation_upgrade");
        owner.setUrl(url);
        Flyway.configure().dataSource(owner).target("3").load().migrate();
        var db = new JdbcTemplate(owner);
        try (var endpoint = new ConversationTestEndpoint(credentials.apiKey()); var client = HttpClient.newHttpClient()) {
            var tests = new ConversationChecks(db, endpoint, credentials, client);
            tests.seedV3(password);
            migrateTwice(url);
            String[] args = {"--server.port=0", "--spring.datasource.url=" + url,
                    "--spring.datasource.username=app_runtime", "--spring.datasource.password=" + RUNTIME_PASSWORD,
                    "--platform.model.allowed-urls=" + endpoint.baseUrl(), "--platform.model.allow-loopback=true",
                    "--platform.model.calls.backoff=10ms", "--platform.conversation.heartbeat=100ms"};
            try (var app = SpringApplication.run(Application.class, args)) {
                tests.check(app, password);
            }
            try (var restarted = SpringApplication.run(Application.class, args)) {
                tests.checkRecovery(restarted, password);
            }
        }
        credentials.check(output.getAll());
        assertThat(output.getAll().contains(ConversationChecks.PROMPT)
                || output.getAll().contains(ConversationChecks.QUESTION.split("\n")[0]))
                .as("no private prompts in logs").isFalse();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void upgradeFromV4ThenImportSearchAndRestore(CapturedOutput output, @TempDir Path temp) throws Exception {
        var credentials = new AccountBrowser.Secrets();
        var password = credentials.password();
        var url = DATABASE.getJdbcUrl().replace("/app", "/knowledge_upgrade");
        var owner = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        var db = new JdbcTemplate(owner);
        db.execute("CREATE DATABASE knowledge_upgrade");
        owner.setUrl(url);
        Flyway.configure().dataSource(owner).target("4").load().migrate();
        try (var endpoint = new KnowledgeTestEndpoint(); var client = HttpClient.newHttpClient()) {
            var tests = new KnowledgeChecks(db, endpoint, credentials, client);
            tests.seedV4(password);
            migrateTwice(url);
            var files = temp.resolve("files");
            try (var app = knowledgeRuntime(url, files, endpoint)) {
                tests.check(app, password);
            }

            // Stop writers, then restore both the database and the matching files into separate locations.
            String dump = "/tmp/knowledge.dump";
            assertThat(DATABASE.execInContainer("pg_dump", "-U", DATABASE.getUsername(), "-Fc", "-f", dump,
                    "knowledge_upgrade").getExitCode()).as("pg_dump").isZero();
            var restoredFiles = Files.createDirectory(temp.resolve("restored"));
            try (var originals = Files.list(files)) {
                for (var file : originals.toList()) Files.copy(file, restoredFiles.resolve(file.getFileName()));
            }
            db.execute("CREATE DATABASE knowledge_restore");
            assertThat(DATABASE.execInContainer("pg_restore", "-U", DATABASE.getUsername(), "--exit-on-error",
                    "-d", "knowledge_restore", dump).getExitCode()).as("pg_restore").isZero();
            String restored = DATABASE.getJdbcUrl().replace("/app", "/knowledge_restore");
            owner.setUrl(restored);
            try (var app = knowledgeRuntime(restored, restoredFiles, endpoint,
                    "--platform.knowledge.capacity=2", "--platform.knowledge.import-timeout=" + KnowledgeChecks.WAIT_LIMIT)) {
                tests.checkRecovery(app, password, restoredFiles);
            }
        }
        credentials.check(output.getAll());
        KnowledgeChecks.checkLogs(output.getAll());
    }

    private static ConfigurableApplicationContext knowledgeRuntime(String url, Path files,
            KnowledgeTestEndpoint endpoint, String... overrides) {
        var args = new java.util.ArrayList<>(List.of("--server.port=0", "--spring.datasource.url=" + url,
                "--spring.datasource.username=app_runtime", "--spring.datasource.password=" + RUNTIME_PASSWORD,
                "--platform.files.root=" + files, "--platform.model.allowed-urls=" + endpoint.baseUrl(),
                "--platform.model.allow-loopback=true", "--platform.conversation.heartbeat=100ms"));
        args.addAll(List.of(overrides));
        return SpringApplication.run(Application.class, args.toArray(String[]::new));
    }

    private static UUID register(AccountBrowser admin, UUID provider, String kind) throws Exception {
        var input = Map.of("providerId", provider, "remoteModel", "same", "kind", kind);
        var model = admin.post("/models", input).expect(201, 200);
        assertThat(model.propertyNames()).containsExactlyInAnyOrder(
                "id", "providerId", "remoteModel", "kind", "enabled", "version", "createdAt");
        admin.post("/models", input).expect(409, 2002);
        return UUID.fromString(model.get("id").stringValue());
    }

    private static void verifyCredentials(AccountBrowser admin, AccountBrowser another,
            ModelConfigService configs, JdbcTemplate db, AccountBrowser.Secrets secrets, Path key) throws Exception {
        String original = secrets.apiKey();
        String other = secrets.apiKey();
        String base = "https://example.invalid/v1";
        var input = Map.of("name", "first", "baseUrl", base, "authType", "BEARER", "apiKey", original);
        var first = admin.post("/model-providers", input).expect(201, 200);
        assertThat(first.propertyNames()).containsExactlyInAnyOrder(
                "id", "name", "baseUrl", "authType", "hasCredential", "enabled", "version", "createdAt");
        assertThat(first.get("hasCredential").booleanValue()).isTrue();
        admin.post("/model-providers", input).expect(409, 2002);
        var second = admin.post("/model-providers", Map.of("name", "second", "baseUrl", base,
                "authType", "BEARER", "apiKey", other)).expect(201, 200);
        UUID a = UUID.fromString(first.get("id").stringValue());
        UUID b = UUID.fromString(second.get("id").stringValue());
        UUID modelA = register(admin, a, "CHAT");
        UUID modelB = register(admin, b, "CHAT");
        assertThat(original.equals(configs.resolve(modelA).apiKey())).isTrue();
        assertThat(db.queryForObject("""
                SELECT octet_length(nonce) = 12 AND octet_length(ciphertext) = 52
                    AND position(convert_to(?, 'UTF8') IN ciphertext) = 0
                FROM model_provider WHERE id = ?
                """, Boolean.class, original, a)).isTrue();
        String path = "/model-providers/" + a + "/credential";
        String left = secrets.apiKey();
        String right = secrets.apiKey();
        var replies = race(() -> admin.put(path, Map.of("version", 0, "apiKey", left)),
                () -> another.put(path, Map.of("version", 0, "apiKey", right)));
        assertThat(replies).extracting(AccountBrowser.Reply::status).containsExactlyInAnyOrder(200, 409);
        for (var reply : replies) {
            if (reply.status() == 200) assertThat(reply.ok().get("version").longValue()).isEqualTo(1);
            else reply.expect(409, 2003);
        }
        String winner = replies.getFirst().status() == 200 ? left : right;
        assertThat(winner.equals(configs.resolve(modelA).apiKey())).isTrue();
        assertThat(other.equals(configs.resolve(modelB).apiKey())).isTrue();

        byte[] saved = Files.readAllBytes(key);
        Files.delete(key);
        admin.put(path, Map.of("version", 1, "apiKey", left)).expect(503, 2007);
        Files.write(key, new SecureRandom().generateSeed(32));
        admin.put(path, Map.of("version", 1, "apiKey", right)).expect(503, 2007);
        Files.write(key, saved);
        assertThat(winner.equals(configs.resolve(modelA).apiKey())).isTrue();
        db.update("""
                UPDATE model_provider dest SET nonce = source.nonce, ciphertext = source.ciphertext
                FROM model_provider source WHERE dest.id = ? AND source.id = ?
                """, b, a);
        assertThatThrownBy(() -> configs.resolve(modelB)).isInstanceOfSatisfying(ModelException.class,
                error -> assertThat(error.code()).isEqualTo(2007));
        assertThat(winner.equals(configs.resolve(modelA).apiKey())).isTrue();
    }

    private static UUID verifyModelActions(AccountBrowser admin, AccountBrowser user, JdbcTemplate db,
            UUID owner, ModelTestEndpoint endpoint) throws Exception {
        String local = endpoint.baseUrl();
        admin.post("/model-providers", Map.of("name", "other", "authType", "NONE", "baseUrl", local + "/x"))
                .expect(400, 2000);
        var saved = admin.post("/model-providers", Map.of("name", "mock", "authType", "NONE", "baseUrl", local))
                .expect(201, 200);
        UUID provider = UUID.fromString(saved.get("id").stringValue());
        assertThat(saved.get("hasCredential").booleanValue()).isFalse();
        var page = admin.get("/model-providers?pageSize=1").ok();
        assertThat(page.get("total").intValue()).isEqualTo(3);
        assertThat(page.get("list").get(0)).isEqualTo(saved);
        admin.get("/model-providers?page=0").expect(400, 1000);
        UUID model = register(admin, provider, "CHAT");
        UUID embedding = register(admin, provider, "EMBEDDING");
        String models = "/models?providerId=" + provider;
        assertThat(admin.get(models).ok().get("total").intValue()).isEqualTo(2);
        admin.get(models + "&pageSize=101").expect(400, 1000);
        admin.get("/models?providerId=" + UUID.randomUUID()).expect(404, 2001);

        String providerPath = "/model-providers/" + provider;
        String modelPath = "/models/" + model;
        String probe = modelPath + "/test-connection";
        var original = Map.of("version", 0, "providerVersion", 0);
        var disable = Map.of("version", 0, "enabled", false);
        var restore = Map.of("version", 1, "enabled", true);
        user.get("/model-providers").expect(403, 1004);
        user.get(models).expect(403, 1004);
        user.post("/model-providers", Map.of()).expect(403, 1004);
        user.post("/models", Map.of()).expect(403, 1004);
        user.put(providerPath + "/credential", Map.of()).expect(403, 1004);
        user.put(providerPath + "/status", disable).expect(403, 1004);
        user.put(modelPath + "/status", disable).expect(403, 1004);
        user.post(probe, original).expect(403, 1004);
        admin.post(probe, Map.of("version", 0, "providerVersion", 0, "prompt", "other")).expect(400, 2000);
        admin.put(providerPath + "/status", disable).ok();
        admin.post(probe, original).expect(409, 2004);
        admin.put(providerPath + "/status", restore).ok();
        admin.post(probe, original).expect(409, 2003);
        admin.put(modelPath + "/status", disable).ok();
        admin.post(probe, Map.of("version", 1, "providerVersion", 2)).expect(409, 2004);
        admin.put(modelPath + "/status", restore).ok();
        endpoint.assertUnused();

        var chat = admin.post(probe, Map.of("version", 2, "providerVersion", 2)).ok();
        assertThat(chat.get("attempts").intValue()).isEqualTo(3);
        assertThat(chat.get("inputTokens").isNull() && chat.get("outputTokens").isNull()).isTrue();
        assertThat(chat.get("dimension").isNull()).isTrue();
        UUID request = UUID.fromString(chat.get("requestId").stringValue());
        assertThat(db.queryForList("""
                SELECT status FROM model_call WHERE request_id = ? AND owner_id = ? AND model_id = ?
                    AND provider_version = 2 AND model_version = 2 AND finished_at IS NOT NULL
                    AND duration_ms IS NOT NULL AND NOT remote_unknown ORDER BY attempt
                """, String.class, request, owner, model)).containsExactly("FAILED", "FAILED", "SUCCEEDED");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM model_call WHERE request_id = ? AND attempt IN (1, 2) AND error_code = 2006
                """, Integer.class, request)).isEqualTo(2);
        assertThat(db.queryForObject("""
                SELECT input_tokens = 2 AND output_tokens = 3 AND first_response_ms IS NOT NULL
                FROM model_call WHERE request_id = ? AND attempt = 3
                """, Boolean.class, request)).isTrue();
        var vector = admin.post("/models/" + embedding + "/test-connection",
                Map.of("version", 0, "providerVersion", 2)).ok();
        assertThat(vector.get("dimension").intValue()).isEqualTo(3);
        assertThat(vector.get("inputTokens").intValue()).isEqualTo(1);
        assertThat(vector.get("outputTokens").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT count(*) FROM model_call", Integer.class)).isEqualTo(4);
        endpoint.assertComplete();
        return model;
    }

    private static int initialize(AccountService accounts, String name, String initial) {
        try {
            accounts.initializeAdmin(name, initial);
            return 0;
        } catch (AccountException error) {
            return error.code();
        }
    }

    static <T> List<T> race(Callable<T> left, Callable<T> right) throws Exception {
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
