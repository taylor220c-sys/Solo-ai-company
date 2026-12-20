package local.agent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Loopback only. Each successful read of messages records one actual provider request. */
final class ConversationTestEndpoint implements AutoCloseable {
    static final String ANSWER = "你好🌏\n第二行";
    private static final String TEXT = """
            data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"same","choices":[{"index":0,"delta":{"role":"assistant","content":"你好🌏\\n第二行"}}]}

            """;
    private static final String END = """
            data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"same","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"same","choices":[],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}

            data: [DONE]

            """;
    private final JsonMapper json = new JsonMapper();
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final List<JsonNode> messages = new CopyOnWriteArrayList<>();
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private final AtomicBoolean limited = new AtomicBoolean();

    ConversationTestEndpoint(String marker) throws IOException {
        server.createContext("/", exchange -> respond(exchange, marker));
        server.setExecutor(Thread::startVirtualThread);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private void respond(HttpExchange exchange, String marker) throws IOException {
        try (exchange) {
            var body = json.readTree(exchange.getRequestBody().readAllBytes());
            var input = body.get("messages");
            messages.add(input);
            if (!exchange.getRequestURI().toString().equals("/v1/chat/completions")
                    || exchange.getRequestHeaders().containsKey("Authorization")
                    || !body.path("stream").asBoolean() || !"same".equals(body.path("model").asString())) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            var text = input.get(input.size() - 1).get("content").stringValue();
            if (text.equals("限流") && limited.compareAndSet(false, true)) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.sendResponseHeaders(429, 0);
                exchange.getResponseBody().write("""
                        {"error":{"code":"rate_limit_exceeded","type":"rate_limit_exceeded","message":"%s"}}
                        """.formatted(marker).getBytes(UTF_8));
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write(TEXT.getBytes(UTF_8));
            output.flush();
            if (text.equals("中断")) return; // No finish marker. Retrying would bill the same turn twice.
            if (text.equals("停止")) {
                try {
                    for (int i = 0; i < 400; i++) {
                        output.write(": waiting\n\n".getBytes(UTF_8));
                        output.flush();
                        Thread.sleep(50);
                    }
                } catch (IOException closed) {
                    disconnected.countDown();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            output.write(END.getBytes(UTF_8));
        }
    }

    void expectCalls(int count) {
        assertThat(messages.size()).as("actual provider requests").isEqualTo(count);
    }

    void expectMessages(int index, String... expected) {
        var items = messages.get(index);
        assertThat(items.size()).isEqualTo(expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertThat(items.get(i).get("role").stringValue()).isEqualTo(i == 0 ? "system"
                    : i % 2 == 1 ? "user" : "assistant");
            assertThat(items.get(i).get("content").stringValue()).isEqualTo(expected[i]);
        }
    }

    void awaitDisconnect() throws InterruptedException {
        assertThat(disconnected.await(10, TimeUnit.SECONDS)).as("provider connection cancelled").isTrue();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
