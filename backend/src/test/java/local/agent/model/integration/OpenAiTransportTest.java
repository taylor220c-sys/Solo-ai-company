package local.agent.model.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import local.agent.model.api.ModelGateway.Message;
import local.agent.model.integration.OpenAiTransport.Failure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(45)
class OpenAiTransportTest {
    private static final List<Message> MESSAGES = List.of(new Message("user", "hi"));
    private static final String CHUNK = """
            data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"same","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"}}]}

            """;
    private static final String END = """
            data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"same","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: [DONE]

            """;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final String keyA = UUID.randomUUID().toString();
    private final String keyB = UUID.randomUUID().toString();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger invalid = new AtomicInteger();
    private final CountDownLatch received = new CountDownLatch(1);
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private HttpServer server;
    private String url;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.setExecutor(Thread::startVirtualThread);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        assertThat(invalid.get()).as("unexpected path, model or credentials").isZero();
    }

    private OpenAiTransport transport(String name) {
        String key = switch (name) {
            case "first" -> keyA;
            case "second" -> keyB;
            default -> null;
        };
        return new OpenAiTransport(url + "/" + name + "/v1", key, "same", TIMEOUT, TIMEOUT,
                TIMEOUT, TIMEOUT, 8192);
    }

    @Test
    void isolatesCredentialsAndReturnsOnlyReportedUsage() {
        for (var name : List.of("first", "second", "anonymous")) {
            try (var client = transport(name)) {
                var output = client.chat(MESSAGES, null);
                assertThat(output.text()).isEqualTo("你好");
                assertThat(output.inputTokens()).isNull();
                assertThat(output.outputTokens()).isNull();
            }
            try (var client = transport(name)) {
                var text = new StringBuilder();
                var output = client.chat(MESSAGES, text::append);
                assertThat(text.toString()).isEqualTo("你好");
                assertThat(output.text()).isNull();
                assertThat(output.inputTokens()).isNull();
                assertThat(output.outputTokens()).isNull();
            }
            try (var client = transport(name)) {
                var output = client.embed(List.of("one", "two"));
                assertThat(output.vectors().getFirst()).containsExactly(1, 2);
                assertThat(output.vectors().getLast()).containsExactly(3, 4);
                assertThat(output.inputTokens()).isNull();
            }
        }
        assertThat(calls.get()).isEqualTo(9);
    }

    @Test
    void neverFollowsRedirectsOrRetriesInternallyAndSanitizesFailures() {
        for (var name : List.of("drop", "redirect", "503", "429", "quota", "unknown-limit", "401", "403", "bad-json", "large")) {
            int before = calls.get();
            try (var client = transport(name)) {
                var error = assertThrows(Failure.class, () -> client.chat(MESSAGES, null));
                assertThat(error).hasNoCause().hasMessageNotContaining(keyA);
                assertThat(error.code()).as(name).isEqualTo(switch (name) {
                    case "drop" -> 2013;
                    case "401", "403" -> 2008;
                    case "quota" -> 2009;
                    case "429", "unknown-limit" -> 2006;
                    case "503" -> 2011;
                    default -> 2010;
                });
                assertThat(error.retryable()).isEqualTo(name.equals("503") || name.equals("429"));
                if (name.equals("429")) assertThat(error.retryAfter()).isEqualTo(Duration.ofSeconds(3));
            }
            assertThat(calls.get()).as(name).isEqualTo(before + 1);
        }
    }

    @Test
    void rejectsIncompleteStreamsAndIncorrectEmbeddingData() {
        try (var client = transport("truncated")) {
            var text = new StringBuilder();
            var error = assertThrows(Failure.class, () -> client.chat(MESSAGES, text::append));
            assertThat(text.toString()).isEqualTo("你好");
            assertThat(error.retryable()).isFalse();
            assertThat(error.remoteUnknown()).isTrue();
        }
        for (var name : List.of("count", "dimension", "index", "infinite", "missingIndex")) {
            try (var client = transport(name)) {
                var error = assertThrows(Failure.class, () -> client.embed(List.of("one", "two")));
                assertThat(error.code()).as(name).isEqualTo(2010);
            }
        }
    }

    @Test
    void refusesSpecialNetworksAndUnencryptedPublicUrls() {
        for (var ip : List.of("127.0.0.1", "10.0.0.1", "192.168.1.2", "169.254.169.254", "100.64.0.3",
                "0.0.0.0", "::1", "fd00::1", "fe80::2", "2001:db8::1", "2002::1")) {
            assertThat(OpenAiTransport.isPublic(InetAddress.ofLiteral(ip))).as(ip).isFalse();
        }
        for (var root : List.of("http://example.org/v1", "http://10.0.0.1/v1", "https://169.254.169.254/v1")) {
            assertThrows(Failure.class, () -> new OpenAiTransport(root, keyA, "same",
                    TIMEOUT, TIMEOUT, TIMEOUT, TIMEOUT, 8192));
        }
    }

    @Test
    void enforcesResponseStreamIdleAndOverallTimeouts() {
        Duration shortLimit = Duration.ofMillis(175);
        for (String id : List.of("before", "idle", "during")) {
            try (var client = new OpenAiTransport(url + "/" + id + "/v1", null, "same", TIMEOUT,
                    id.equals("before") ? shortLimit : TIMEOUT, id.equals("idle") ? shortLimit : TIMEOUT,
                    id.equals("during") ? shortLimit : TIMEOUT, 8192)) {
                var error = assertThrows(Failure.class, () -> client.chat(MESSAGES, text -> {}));
                assertThat(error.code()).as(id).isEqualTo(2012);
                assertThat(error.retryable()).isFalse();
                assertThat(error.remoteUnknown()).isTrue();
            }
        }
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void stopsBeforeFirstResponse() throws Exception {
        cancel("before");
    }

    @Test
    void stopsWhileReadingChunks() throws Exception {
        cancel("during");
    }

    private void cancel(String name) throws Exception {
        var chunk = new CountDownLatch(1);
        var client = transport(name);
        var task = new FutureTask<>(() -> {
            try (client) {
                return assertThrows(Failure.class, () -> client.chat(MESSAGES, text -> chunk.countDown()));
            }
        });
        Thread.startVirtualThread(task);
        try {
            assertThat((name.equals("before") ? received : chunk).await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            client.cancel();
        }
        assertThat(task.get(5, TimeUnit.SECONDS).retryable()).isFalse();
        assertThat(disconnected.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(calls.get()).isOne();
    }

    private void handle(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        String id = path.split("/")[1];
        String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8).replace(" ", "");
        boolean embedding = path.endsWith("/embeddings");
        String expected = switch (id) {
            case "first" -> "Bearer " + keyA;
            case "second" -> "Bearer " + keyB;
            default -> null;
        };
        if (!path.equals("/" + id + "/v1/" + (embedding ? "embeddings" : "chat/completions"))
                || !java.util.Objects.equals(expected, exchange.getRequestHeaders().getFirst("Authorization"))
                || !body.contains("\"model\":\"same\"")) {
            invalid.incrementAndGet();
            exchange.close();
            return;
        }
        received.countDown();
        try (exchange) {
            if (id.equals("drop")) return;
            if (id.equals("redirect")) {
                exchange.getResponseHeaders().add("Location", url + "/unexpected");
                exchange.sendResponseHeaders(307, -1);
                return;
            }
            if (body.contains("\"stream\":true")) {
                stream(exchange, id);
                return;
            }
            boolean error = List.of("429", "quota", "503", "401", "403").contains(id);
            String code = id.equals("quota") ? "insufficient_quota" : "rate_limit_exceeded";
            String reply;
            int status = 200;
            if (id.equals("unknown-limit")) {
                status = 429;
                reply = "{\"error\":{\"message\":\"unclassified\"}}";
            } else if (error) {
                status = id.equals("quota") ? 429 : Integer.parseInt(id);
                exchange.getResponseHeaders().add("Retry-After", id.equals("429") ? "3" : "0");
                reply = "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + keyA + "\"}}";
            } else if (embedding) {
                String extra = switch (id) {
                    case "index" -> ",{\"index\":1,\"embedding\":[1,2]}";
                    case "missingIndex" -> ",{\"embedding\":[1,2]}";
                    case "dimension" -> ",{\"index\":0,\"embedding\":[1]}";
                    case "infinite" -> ",{\"index\":0,\"embedding\":[1e100,2]}";
                    case "count" -> "";
                    default -> ",{\"index\":0,\"embedding\":[1,2]}";
                };
                reply = "{\"object\":\"list\",\"model\":\"same\",\"data\":[{\"index\":1,\"embedding\":[3,4]}" + extra + "]}";
            } else {
                reply = switch (id) {
                    case "bad-json" -> "{invalid";
                    case "large" -> " ".repeat(8193);
                    default -> """
                            {"id":"x","object":"chat.completion","created":1,"model":"same",
                             "choices":[{"index":0,"message":{"role":"assistant","content":"你好"},"finish_reason":"stop"}]}
                            """;
                };
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, 0);
            exchange.getResponseBody().write(reply.getBytes(UTF_8));
        }
    }

    private void stream(HttpExchange exchange, String id) throws IOException {
        try {
            if (id.equals("before")) Thread.sleep(400);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            out.write(CHUNK.getBytes(UTF_8));
            out.flush();
            if (id.equals("idle")) Thread.sleep(650);
            if (id.equals("before") || id.equals("during")) {
                for (int i = 0; i < 100; i++) {
                    out.write((": " + "x".repeat(40) + "\n\n").getBytes(UTF_8));
                    out.flush();
                    Thread.sleep(30);
                }
            }
            if (!id.equals("truncated")) out.write(END.getBytes(UTF_8));
        } catch (IOException disconnectedClient) {
            if (!id.equals("before") && !id.equals("during") && !id.equals("idle")) throw disconnectedClient;
            disconnected.countDown();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
