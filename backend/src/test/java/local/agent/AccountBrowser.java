package local.agent;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Each instance has an independent session. Never include request bodies or cookies in test failures. */
final class AccountBrowser {
    private static final JsonMapper JSON = new JsonMapper();
    private final HttpClient http;
    private final Secrets secrets;
    private String base;
    private String cookie;
    private String csrf;

    static final class Secrets {
        private final Set<String> values = ConcurrentHashMap.newKeySet();

        String password() {
            // The random marker also catches leaks after whitespace normalization.
            String marker = UUID.randomUUID().toString();
            values.add(marker);
            return " " + marker + " + 密码 ";
        }

        String apiKey() {
            String key = UUID.randomUUID().toString();
            values.add(key);
            return key;
        }

        void check(String text) {
            assertThat(values.stream().noneMatch(text::contains)).as("no password or session id").isTrue();
            assertThat(text.contains("pbkdf2-sha256-v1")).as("no password hash").isFalse();
        }
    }

    AccountBrowser(HttpClient http, ConfigurableApplicationContext app, Secrets secrets) {
        this.http = http;
        this.secrets = secrets;
        connect(app);
    }

    void connect(ConfigurableApplicationContext app) {
        base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + "/api/v1";
    }

    void refreshToken() throws Exception {
        csrf = get("/csrf-tokens/current").ok().get("token").stringValue();
        assertThat(csrf.isBlank()).isFalse();
    }

    Reply get(String path) throws Exception {
        return request("GET", path, null);
    }

    Reply login(String username, String password) throws Exception {
        return loginForm("username=" + URLEncoder.encode(username, UTF_8)
                + "&password=" + URLEncoder.encode(password, UTF_8));
    }

    Reply loginForm(String body) throws Exception {
        return request("POST", "/sessions", body);
    }

    JsonNode signIn(String username, String password) throws Exception {
        refreshToken();
        var before = cookie;
        var user = login(username, password).ok();
        assertThat(cookie != null && !cookie.equals(before)).as("rotated session").isTrue();
        refreshToken();
        return user;
    }

    Reply change(String current, String next) throws Exception {
        return post("/users/current/change-password", Map.of("currentPassword", current, "newPassword", next));
    }

    Reply post(String path, Map<String, ?> body) throws Exception {
        return request("POST", path, JSON.writeValueAsString(body));
    }

    Reply put(String path, Map<String, ?> body) throws Exception {
        return request("PUT", path, JSON.writeValueAsString(body));
    }

    Reply delete(String path) throws Exception {
        return request("DELETE", path, null);
    }

    Reply upload(String path, long version, String name, byte[] bytes) throws IOException, InterruptedException {
        String boundary = UUID.randomUUID().toString();
        String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"version\"\r\n\r\n"
                + version + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + name + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
        var request = builder("POST", path)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(header),
                        HttpRequest.BodyPublishers.ofByteArray(bytes),
                        HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"))).build();
        return send(request, path);
    }

    Reply status(String id, Object enabled) throws Exception {
        return request("PUT", "/users/" + id + "/status", JSON.writeValueAsString(Map.of("enabled", enabled)));
    }

    Reply logout() throws Exception {
        return request("DELETE", "/sessions/current", null);
    }

    Stream<String> stream(String path, Map<String, ?> body) throws IOException, InterruptedException {
        var request = build("POST", path, JSON.writeValueAsString(body));
        var response = http.send(request, HttpResponse.BodyHandlers.ofLines());
        var lines = response.body();
        try {
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
            return lines.peek(secrets::check);
        } catch (AssertionError failure) {
            lines.close();
            throw failure;
        }
    }

    private HttpRequest.Builder builder(String method, String path) {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20));
        if (cookie != null) request.header("Cookie", cookie);
        if (csrf != null && !method.equals("GET")) request.header("X-CSRF-TOKEN", csrf);
        return request;
    }

    private HttpRequest build(String method, String path, String body) {
        var request = builder(method, path);
        if (body != null) request.header("Content-Type", path.equals("/sessions")
                ? "application/x-www-form-urlencoded" : "application/json");
        var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return request.method(method, publisher).build();
    }

    private Reply request(String method, String path, String body) throws IOException, InterruptedException {
        return send(build(method, path, body), path);
    }

    private Reply send(HttpRequest request, String path) throws IOException, InterruptedException {
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        for (String header : response.headers().allValues("Set-Cookie")) {
            if (header.startsWith("JSESSIONID=")) {
                cookie = header.split(";", 2)[0];
                var value = cookie.substring("JSESSIONID=".length());
                if (!value.isEmpty()) {
                    secrets.values.add(value);
                    String flags = header.toLowerCase(Locale.ROOT);
                    assertThat(flags.contains("httponly") && flags.contains("samesite=lax")).isTrue();
                }
            }
        }
        secrets.check(response.body());
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        var result = JSON.readTree(response.body());
        assertThat(result.propertyNames()).containsExactlyInAnyOrder("code", "message", "data");
        return new Reply(request.method() + " " + path, response.statusCode(), result);
    }

    record Reply(String operation, int status, JsonNode result) {
        JsonNode ok() {
            return expect(200, 200);
        }

        JsonNode expect(int expectedStatus, int expectedCode) {
            assertThat(status).as(operation).isEqualTo(expectedStatus);
            assertThat(result.get("code").intValue()).as(operation).isEqualTo(expectedCode);
            assertThat(result.get("message").isString()).as(operation).isTrue();
            if (expectedStatus >= 400) {
                assertThat(result.get("data").isNull()).as(operation).isTrue();
            }
            return result.get("data");
        }
    }
}
