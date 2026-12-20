package local.agent;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static local.agent.ConversationTestEndpoint.ANSWER;
import static org.assertj.core.api.Assertions.assertThat;

/** HTTP-level checks with the real MVC server, model client and a migrated PostgreSQL database. */
final class ConversationChecks {
    static final String PROMPT = "仅供测试的系统设置";
    static final String QUESTION = "私人问题\n原文 🌏";
    private static final JsonMapper JSON = new JsonMapper();
    private final JdbcTemplate db;
    private final ConversationTestEndpoint endpoint;
    private final AccountBrowser.Secrets credentials;
    private final HttpClient client;
    private final UUID model = UUID.randomUUID();
    private final UUID provider = UUID.randomUUID();
    private final UUID interrupted = UUID.randomUUID();

    ConversationChecks(JdbcTemplate db, ConversationTestEndpoint endpoint, AccountBrowser.Secrets credentials,
            HttpClient client) {
        this.db = db;
        this.endpoint = endpoint;
        this.credentials = credentials;
        this.client = client;
    }

    void seedV3(String password) {
        var encoder = new Pbkdf2PasswordEncoder("", 16, 600_000,
                Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
        String hash = "pbkdf2-sha256-v1$600000$" + encoder.encode(password);
        db.update("""
                INSERT INTO platform_user (id, username, role, password_hash, temporary_until)
                VALUES (gen_random_uuid(), 'owner', 'ADMIN', ?, null),
                       (gen_random_uuid(), 'alice', 'USER', ?, null),
                       (gen_random_uuid(), 'bob', 'USER', ?, null),
                       (gen_random_uuid(), 'temporary', 'USER', ?, now() + interval '1 day')
                """, hash, hash, hash, hash);
        db.update("INSERT INTO model_provider (id, name, base_url, auth_type) VALUES (?, 'local', ?, 'NONE')",
                provider, endpoint.baseUrl());
        db.update("INSERT INTO model_config (id, provider_id, remote_model, kind) VALUES (?, ?, 'same', 'CHAT')",
                model, provider);
    }

    void check(ConfigurableApplicationContext app, String password) throws Exception {
        var admin = new AccountBrowser(client, app, credentials);
        var alice = new AccountBrowser(client, app, credentials);
        var bob = new AccountBrowser(client, app, credentials);
        var other = new AccountBrowser(client, app, credentials);
        other.get("/agent-options").expect(401, 1002);
        other.get("/conversations").expect(401, 1002);
        other.post("/conversations", Map.of()).expect(403, 1006);
        other.signIn("temporary", password);
        other.get("/agent-options").expect(403, 1005);
        other.post("/conversations", Map.of()).expect(403, 1005);
        other.logout().ok();
        other.signIn("owner", password);
        admin.signIn("owner", password);
        var owner = UUID.fromString(alice.signIn("alice", password).get("id").stringValue());
        bob.signIn("bob", password);

        UUID agent = configure(admin, alice);
        String path = "/agents/" + agent;
        var create = Map.of("agentId", agent, "revision", 0);
        UUID id = UUID.fromString(alice.post("/conversations", create).expect(201, 200).get("id").stringValue());
        String turns = "/conversations/" + id + "/turns";
        var rename = Map.of("name", "改名", "systemPrompt", PROMPT, "modelId", model, "version", 2);
        var edits = ApplicationIntegrationTest.race(() -> admin.put(path, rename), () -> other.put(path, rename));
        assertThat(edits).extracting(AccountBrowser.Reply::status).containsExactlyInAnyOrder(200, 409);
        for (var edit : edits) {
            if (edit.status() == 409) edit.expect(409, 3003);
            else {
                var updated = edit.ok();
                assertThat(updated.get("version").intValue()).isEqualTo(3);
                assertThat(updated.get("revision").intValue()).isZero();
            }
        }
        var summary = alice.get("/conversations").ok().get("list").get(0);
        assertThat(summary.propertyNames()).containsExactlyInAnyOrder(
                "id", "agentName", "agentId", "revision", "createdAt");
        assertThat(summary.get("agentName").stringValue()).isEqualTo("测试助手");
        alice.post(turns, Map.of("clientRequestId", UUID.randomUUID(), "text", "q", "role", "system")).expect(400, 4000);
        alice.post(turns, send("x".repeat(8193))).expect(400, 4000);
        alice.post(turns, send("x".repeat(65537))).expect(413, 4008);
        alice.get(turns + "?limit=101").expect(400, 4000);
        alice.get(turns + "?cursor=invalid").expect(400, 4000);
        endpoint.expectCalls(0);

        UUID request = UUID.randomUUID();
        UUID turn = readTurn(alice, turns, request, QUESTION, 1, true);
        assertThat(db.queryForObject("""
                SELECT status = 'SUCCEEDED' AND owner_id = ? AND agent_id = ? AND model_id = ?
                    AND system_prompt = ? AND revision = 0 AND input_tokens = 2 AND output_tokens = 3
                    AND duration_ms IS NOT NULL AND finished_at IS NOT NULL
                FROM agent_run WHERE id = ?
                """, Boolean.class, owner, agent, model, PROMPT, turn)).isTrue();
        for (var viewer : List.of(admin, bob)) {
            assertThat(viewer.get("/conversations").ok().get("list").isEmpty()).isTrue();
            viewer.get(turns).expect(404, 4001);
            viewer.get(turns + "/" + request).expect(404, 4001);
            viewer.post(turns, send("窃取")).expect(404, 4001);
        }
        alice.post(turns, Map.of("clientRequestId", request, "text", "改写")).expect(409, 4002);
        endpoint.expectCalls(1);
        endpoint.expectMessages(0, PROMPT, QUESTION);

        cancelAndRejectConcurrentTurns(alice, turns, app.getBean(MeterRegistry.class));
        readTurn(alice, turns, UUID.randomUUID(), "中断", 3, false);
        endpoint.expectCalls(3);
        readTurn(alice, turns, UUID.randomUUID(), "限流", 4, true);
        endpoint.expectCalls(5);
        for (int i : List.of(3, 4)) endpoint.expectMessages(i, PROMPT, QUESTION, ANSWER, "限流");
        assertThat(db.queryForObject("SELECT count(*) FROM model_call WHERE attempt = 2 AND status = 'SUCCEEDED'",
                Integer.class)).isOne();

        admin.put(path + "/status", Map.of("enabled", false, "version", 3)).ok();
        alice.post(turns, send("停用")).expect(409, 3004);
        assertThat(alice.get(turns).ok().get("list").size()).isEqualTo(4);
        admin.put(path + "/status", Map.of("enabled", true, "version", 4)).ok();
        readTurn(alice, turns, UUID.randomUUID(), "继续", 5, true);
        endpoint.expectMessages(5, PROMPT, QUESTION, ANSWER, "限流", ANSWER, "继续");
        var changed = admin.put(path, Map.of("name", "改名", "systemPrompt", "新设置",
                "modelId", model, "version", 5)).ok();
        assertThat(changed.get("revision").intValue()).isOne();
        alice.post("/conversations", create).expect(409, 3005);
        alice.post(turns, send("不应发送")).expect(409, 3005);
        assertThat(alice.get(turns).ok().get("list").size()).isEqualTo(5);
        endpoint.expectCalls(6);

        var session = alice.post("/conversations", Map.of("agentId", agent, "revision", 1)).expect(201, 200);
        var newId = UUID.fromString(session.get("id").stringValue());
        readTurn(alice, "/conversations/" + newId + "/turns", UUID.randomUUID(), "新会话", 1, true);
        endpoint.expectMessages(6, "新设置", "新会话");
        alice.get("/conversations/" + newId + "/turns?cursor=" + turn).expect(400, 4000);
        bob.get("/conversations?cursor=" + id).expect(400, 4000);
        paginationAndInterruptedRows(alice, owner, agent, newId);
    }

    private UUID configure(AccountBrowser admin, AccountBrowser user) throws Exception {
        var input = Map.of("name", " 测试助手 ", "modelId", model, "systemPrompt", PROMPT);
        user.get("/agents").expect(403, 1004);
        user.post("/agents", input).expect(403, 1004);
        var embedding = admin.post("/models", Map.of("providerId", provider, "remoteModel", "embed",
                "kind", "EMBEDDING")).expect(201, 200);
        admin.post("/agents", Map.of("name", "隐患", "modelId", embedding.get("id").stringValue(),
                "systemPrompt", PROMPT)).expect(409, 3004);
        var saved = admin.post("/agents", input).expect(201, 200);
        UUID agent = UUID.fromString(saved.get("id").stringValue());
        String path = "/agents/" + agent;
        assertThat(admin.get(path).ok()).isEqualTo(saved);
        admin.post("/agents", input).expect(409, 3002);
        assertThat(admin.get("/agents").ok().get("list").get(0).has("systemPrompt")).isFalse();
        user.get(path).expect(403, 1004);
        user.put(path, input).expect(403, 1004);
        assertThat(user.get("/agent-options").ok().get("list").get(0).propertyNames())
                .containsExactlyInAnyOrder("id", "name", "revision");
        String status = "/models/" + model + "/status";
        var disable = Map.of("enabled", false, "version", 0);
        var restore = Map.of("enabled", true, "version", 1);
        admin.put(status, disable).ok();
        user.post("/conversations", Map.of("agentId", agent, "revision", 0)).expect(409, 3004);
        admin.put(path + "/status", disable).ok();
        assertThat(user.get("/agent-options").ok().get("list").isEmpty()).isTrue();
        admin.put(path + "/status", restore).expect(409, 3004);
        admin.put(status, restore).ok();
        admin.put(path + "/status", restore).ok();
        return agent;
    }

    private static Map<String, ?> send(String text) {
        return Map.of("clientRequestId", UUID.randomUUID(), "text", text);
    }

    private static JsonNode event(Iterator<String> lines, String name) {
        String line = lines.next();
        while (line.startsWith(":") || line.isEmpty()) line = lines.next();
        assertThat(line).isEqualTo("event: " + name);
        String data = lines.next();
        assertThat(data).startsWith("data: ");
        assertThat(lines.next()).isEmpty();
        return JSON.readTree(data.substring(6));
    }

    private static UUID readTurn(AccountBrowser user, String turns, UUID requestId, String text,
            int number, boolean success) throws Exception {
        UUID turn;
        String expected = success ? "SUCCEEDED" : "FAILED";
        try (var stream = user.stream(turns, Map.of("clientRequestId", requestId, "text", text))) {
            var lines = stream.iterator();
            var start = event(lines, "start");
            assertThat(start.get("clientRequestId").stringValue()).isEqualTo(requestId.toString());
            assertThat(start.get("turnNo").intValue()).isEqualTo(number);
            turn = UUID.fromString(start.get("turnId").stringValue());
            assertThat(event(lines, "delta").get("text").stringValue()).isEqualTo(ANSWER);
            var end = event(lines, success ? "done" : "error");
            assertThat(end.get("status").stringValue()).isEqualTo(expected);
            if (!success) {
                assertThat(end.get("code").intValue()).isEqualTo(3012);
                assertThat(end.get("remoteUnknown").booleanValue()).isTrue();
            }
            assertThat(lines.hasNext()).isFalse();
        }
        var saved = user.get(turns + "/" + requestId).ok();
        assertThat(saved.get("turnId").stringValue()).isEqualTo(turn.toString());
        assertThat(saved.get("status").stringValue()).isEqualTo(expected);
        assertThat(saved.get("userText").stringValue()).isEqualTo(text);
        assertThat(saved.get("assistantText").stringValue()).isEqualTo(ANSWER);
        assertThat(saved.get("finishedAt").isNull()).isFalse();
        return turn;
    }

    private void cancelAndRejectConcurrentTurns(AccountBrowser user, String turns, MeterRegistry registry)
            throws Exception {
        var input = send("停止");
        var writers = registry.get("conversation.writers.active").gauge();
        var calls = registry.get("model.calls.active").gauge();
        UUID id;
        try (var stream = user.stream(turns, input)) {
            var lines = stream.iterator();
            id = UUID.fromString(event(lines, "start").get("turnId").stringValue());
            assertThat(event(lines, "delta").get("text").stringValue()).isEqualTo(ANSWER);
            assertThat(writers.value()).isEqualTo(1);
            assertThat(calls.value()).isEqualTo(1);
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND usename = 'app_runtime' AND xact_start IS NOT NULL
                    """, Integer.class)).isZero();
            user.post(turns, input).expect(409, 4002);
            user.post(turns, send("并发")).expect(409, 4003);
            endpoint.expectCalls(2);
        }
        endpoint.awaitDisconnect();
        // Closing an HTTP stream and the database commits are asynchronous, in either order.
        for (int i = 0; i < 100; i++) {
            if (writers.value() == 0 && calls.value() == 0 && db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM conversation_turn WHERE id = ? AND status = 'CANCELLED')
                       AND EXISTS (SELECT 1 FROM agent_run WHERE id = ? AND status = 'CANCELLED')
                       AND EXISTS (SELECT 1 FROM model_call WHERE status = 'CANCELLED')
                    """, Boolean.class, id, id)) {
                var saved = user.get(turns + "/" + input.get("clientRequestId")).ok();
                assertThat(saved.get("assistantText").stringValue()).isEqualTo(ANSWER);
                assertThat(saved.get("errorCode").intValue()).isEqualTo(4006);
                assertThat(saved.get("remoteUnknown").booleanValue()).isTrue();
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("cancellation must release both permits and commit all three terminal states");
    }

    private void paginationAndInterruptedRows(AccountBrowser user, UUID owner, UUID agent, UUID id) throws Exception {
        String path = "/conversations/" + id + "/turns";
        var page = user.get("/conversations?limit=1").ok();
        assertThat(page.get("list").get(0).get("id").stringValue()).isEqualTo(id.toString());
        String next = URLEncoder.encode(page.get("nextCursor").stringValue(), UTF_8);
        var older = user.get("/conversations?limit=1&cursor=" + next).ok();
        assertThat(older.get("list").get(0).get("id").stringValue()).isNotEqualTo(id.toString());
        assertThat(older.get("hasMore").booleanValue()).isFalse();

        // Seed the other 40 rows with exactly the same timestamp as the first.
        db.update("""
                INSERT INTO conversation_turn (id, conversation_id, turn_no, client_request_id, user_text,
                        assistant_text, status, created_at, finished_at, duration_ms)
                SELECT gen_random_uuid(), conversation_id, n, gen_random_uuid(), 'Q' || n, 'A' || n, 'SUCCEEDED',
                       created_at, created_at, 0
                FROM conversation_turn CROSS JOIN generate_series(2, 41) AS series(n)
                WHERE conversation_id = ? AND turn_no = 1
                """, id);
        db.update("UPDATE conversation_session SET last_turn_no = 41 WHERE id = ?", id);
        int expected = 41;
        String query = path;
        for (int count : List.of(20, 20, 1)) {
            var batch = user.get(query).ok();
            assertThat(batch.get("list").size()).isEqualTo(count);
            for (var turn : batch.get("list")) assertThat(turn.get("turnNo").intValue()).isEqualTo(expected--);
            assertThat(batch.get("hasMore").booleanValue()).isEqualTo(expected > 0);
            if (expected > 0) query = path + "?cursor=" + URLEncoder.encode(batch.get("nextCursor").stringValue(), UTF_8);
            else assertThat(batch.get("nextCursor").isNull()).isTrue();
        }
        readTurn(user, path, UUID.randomUUID(), "历史窗口", 42, true);
        endpoint.expectMessages(7, "新设置", "Q34", "A34", "Q35", "A35", "Q36", "A36", "Q37", "A37",
                "Q38", "A38", "Q39", "A39", "Q40", "A40", "Q41", "A41", "历史窗口");
        db.update("UPDATE conversation_session SET last_turn_no = 43 WHERE id = ?", id);
        db.update("""
                INSERT INTO conversation_turn (id, conversation_id, turn_no, client_request_id, user_text, status)
                VALUES (?, ?, 43, gen_random_uuid(), '已提交的问题', 'RUNNING')
                """, interrupted, id);
        db.update("""
                INSERT INTO agent_run (id, agent_id, owner_id, revision, model_id, system_prompt, status)
                VALUES (?, ?, ?, 1, ?, '新设置', 'RUNNING')
                """, interrupted, agent, owner, model);
    }

    void checkRecovery(ConfigurableApplicationContext app, String password) throws Exception {
        var user = new AccountBrowser(client, app, credentials);
        user.signIn("alice", password);
        var session = user.get("/conversations").ok().get("list").get(0);
        var first = user.get("/conversations/" + session.get("id").stringValue() + "/turns").ok().get("list").get(0);
        assertThat(first.get("turnId").stringValue()).isEqualTo(interrupted.toString());
        assertThat(first.get("status").stringValue()).isEqualTo("INTERRUPTED");
        assertThat(first.get("errorCode").intValue()).isEqualTo(4007);
        assertThat(first.get("userText").stringValue()).isEqualTo("已提交的问题");
        assertThat(first.get("remoteUnknown").booleanValue()).isTrue();
        assertThat(db.queryForObject("""
                SELECT status = 'INTERRUPTED' AND remote_unknown AND finished_at IS NOT NULL FROM agent_run WHERE id = ?
                """, Boolean.class, interrupted)).isTrue();
        endpoint.expectCalls(8);
    }
}
