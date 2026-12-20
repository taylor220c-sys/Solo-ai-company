package local.agent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

/** Records the actual SDK inputs. All network calls stay on loopback. */
final class KnowledgeTestEndpoint implements AutoCloseable {
    static final String TAIL = "第二批";
    static final String WAIT = "导入期间改密";
    static final String STOP = "停止检索";
    static final String MISS = "没有相关资料";
    final CountDownLatch uploading = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CountDownLatch searching = new CountDownLatch(1);
    final CountDownLatch disconnected = new CountDownLatch(1);
    final AtomicBoolean holdRebuild = new AtomicBoolean();
    final CountDownLatch rebuilding = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);
    final List<List<String>> inputs = new CopyOnWriteArrayList<>();
    final List<JsonNode> chats = new CopyOnWriteArrayList<>();
    private final AtomicBoolean invalidTail = new AtomicBoolean(true);
    private final AtomicBoolean invalidRebuild = new AtomicBoolean(true);
    private final JsonMapper json = new JsonMapper();
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

    KnowledgeTestEndpoint() throws IOException {
        server.createContext("/v1/embeddings", this::embed);
        server.createContext("/v1/chat/completions", this::chat);
        server.setExecutor(Thread::startVirtualThread);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private void embed(HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = json.readTree(exchange.getRequestBody().readAllBytes());
            var model = body.get("model").stringValue();
            var input = body.get("input");
            var texts = input.isArray() ? input.valueStream().map(JsonNode::stringValue).toList()
                    : List.of(input.stringValue());
            inputs.add(texts);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            if (texts.contains(STOP)) {
                searching.countDown();
                try {
                    for (int i = 0; i < 400; i++) {
                        output.write(' ');
                        output.flush();
                        Thread.sleep(50);
                    }
                } catch (IOException closed) {
                    disconnected.countDown();
                }
                return;
            }
            if (texts.contains(WAIT)) {
                uploading.countDown();
                if (!release.await(15, TimeUnit.SECONDS)) return;
            }
            if (holdRebuild.getAndSet(false)) {
                rebuilding.countDown();
                if (!resume.await(15, TimeUnit.SECONDS)) return;
            }
            var data = new ArrayList<Map<String, Object>>();
            for (String text : texts) {
                List<Integer> vector = switch (text) {
                    case MISS -> List.of(-1, 0);
                    case TAIL -> invalidTail.getAndSet(false) ? List.of(0, 0) : List.of(0, 1);
                    default -> text.startsWith("长") ? List.of(0, 1) : List.of(1, 0);
                };
                if (model.equals("new-embedding")) {
                    vector = invalidRebuild.getAndSet(false) ? List.of(0, 0, 0) : List.of(1, 0, 0);
                }
                data.add(Map.of("object", "embedding", "index", data.size(), "embedding", vector));
            }
            output.write(json.writeValueAsBytes(Map.of("object", "list", "model", model, "data", data,
                    "usage", Map.of("prompt_tokens", texts.size(), "total_tokens", texts.size()))));
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        }
    }

    private void chat(HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = json.readTree(exchange.getRequestBody().readAllBytes());
            chats.add(body.get("messages"));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("""
                    data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"chat","choices":[{"index":0,"delta":{"role":"assistant","content":"已答复"}}]}

                    data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"chat","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(UTF_8));
        }
    }

    void expectCalls(int vectors, int replies) {
        assertThat(inputs.size()).as("embedding requests").isEqualTo(vectors);
        assertThat(chats.size()).as("chat requests").isEqualTo(replies);
    }

    @Override
    public void close() {
        release.countDown();
        resume.countDown();
        server.stop(0);
    }
}
