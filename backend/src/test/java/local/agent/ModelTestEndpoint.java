package local.agent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.jdbc.core.JdbcTemplate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Test-only loopback server that also observes the application database while it is waiting. */
final class ModelTestEndpoint implements AutoCloseable {
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger committed = new AtomicInteger();
    private final String marker;

    ModelTestEndpoint(String marker) throws IOException {
        this.marker = marker;
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    void observe(JdbcTemplate db) {
        server.createContext("/", exchange -> respond(exchange, db));
        server.start();
    }

    private void respond(HttpExchange exchange, JdbcTemplate db) throws IOException {
        try (exchange) {
            int attempt = calls.incrementAndGet();
            boolean vector = attempt == 4;
            String expected = vector ? "/v1/embeddings" : "/v1/chat/completions";
            if (!exchange.getRequestURI().toString().equals(expected)
                    || !exchange.getRequestMethod().equals("POST")
                    || exchange.getRequestHeaders().containsKey("Authorization")) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            exchange.getRequestBody().readAllBytes();
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT (SELECT count(*) FROM model_call WHERE status = 'RUNNING') = 1
                    AND NOT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND usename = current_user
                            AND pid <> pg_backend_pid() AND xact_start IS NOT NULL
                    )
                    """, Boolean.class))) {
                committed.incrementAndGet();
            }
            String response;
            if (attempt <= 2) {
                exchange.getResponseHeaders().set("Retry-After", "0");
                response = """
                        {"error":{"code":"rate_limit_exceeded","type":"rate_limit_exceeded","message":"%s"}}
                        """.formatted(marker);
            } else if (vector) {
                response = """
                        {"object":"list","model":"same",
                         "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2,0.3]}],
                         "usage":{"prompt_tokens":1,"total_tokens":1}}
                        """;
            } else {
                response = """
                        {"id":"c","object":"chat.completion","created":1,"model":"same",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}
                        """.formatted(marker);
            }
            byte[] bytes = response.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(attempt <= 2 ? 429 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    void assertUnused() {
        assertThat(calls.get()).isZero();
    }

    void assertComplete() {
        assertThat(calls.get()).isEqualTo(4);
        assertThat(committed.get()).as("every request starts after commit, without an open transaction").isEqualTo(4);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
