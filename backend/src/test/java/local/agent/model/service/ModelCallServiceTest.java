package local.agent.model.service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway.Chunk;
import local.agent.model.api.ModelGateway.Message;
import local.agent.model.repository.ModelCallRepository;
import local.agent.platform.api.UserIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(45)
class ModelCallServiceTest {
    private static final Duration BUDGET = Duration.ofSeconds(15);
    private static final List<Message> INPUT = List.of(new Message("user", "test"));
    private static final CallSettings SETTINGS = new CallSettings(2, 1, 2, BUDGET, BUDGET, BUDGET, BUDGET,
            BUDGET, 3, Duration.ofMillis(20), 2, 128, 4096);
    private final UUID model = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger version = new AtomicInteger();
    private final List<String> states = new CopyOnWriteArrayList<>();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch vectorReceived = new CountDownLatch(1);
    private HttpServer server;
    private ModelCallService service;
    private volatile String scenario;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Thread::startVirtualThread);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                if (path.startsWith("/vector/")) {
                    vectorReceived.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    return;
                }
                if (path.startsWith("/slow/")) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write("""
                            data: {"id":"a","object":"chat.completion.chunk","created":1,"model":"demo","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"}}]}

                            """.getBytes(UTF_8));
                    exchange.getResponseBody().flush();
                    release.await(10, TimeUnit.SECONDS);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (path.startsWith("/ok/")) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write("""
                            {"id":"a","object":"chat.completion","created":1,"model":"demo",
                            "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}
                            """.getBytes(UTF_8));
                } else {
                    if (path.startsWith("/rotate/")) version.incrementAndGet();
                    if (path.startsWith("/wait/")) exchange.getResponseHeaders().set("Retry-After", "120");
                    exchange.sendResponseHeaders(429, 0);
                    String reason = path.startsWith("/quota/") ? "insufficient_quota" : "rate_limit_exceeded";
                    exchange.getResponseBody().write(("{\"error\":{\"code\":\"" + reason + "\"}}").getBytes(UTF_8));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        var user = new UserIdentity(UUID.randomUUID(), "operator", "ADMIN", false);
        var configs = new ModelConfigService(null, null, null, null, null, null) {
            @Override public Target resolve(UUID id) {
                String route = id.equals(other) ? "ok" : scenario;
                String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + route + "/v1";
                String kind = "vector".equals(scenario) ? "EMBEDDING" : "CHAT";
                return new Target(id, version.get(), 0, base, null, "demo", kind);
            }
        };
        var tx = new TransactionTemplate() {
            @Override public <T> T execute(TransactionCallback<T> work) { return work.doInTransaction(null); }
        };
        service = new ModelCallService(() -> user, configs, new Records(), SETTINGS, tx, registry);
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        registry.close();
    }

    @Test
    void checkingAChatModelVerifiesItsKindWithoutStartingAnAttempt() {
        scenario = "ok";
        var limits = service.checkChatModel(model);
        assertThat(limits.maxItems()).isEqualTo(SETTINGS.maxItems());
        assertThat(limits.maxCharacters()).isEqualTo(SETTINGS.maxCharacters());
        scenario = "vector";
        assertThat(assertThrows(ModelException.class, () -> service.checkChatModel(model)).code())
                .isEqualTo(2000);
        assertThat(calls.get()).isZero();
        assertThat(states).isEmpty();
    }

    @Test
    void capsRetriesAndChecksBudgetAndConfigurationBeforeSendingAgain() {
        for (var item : List.of("retry", "quota", "wait", "rotate")) {
            scenario = item;
            calls.set(0);
            int code = assertThrows(ModelException.class, () -> service.chat(model, INPUT, BUDGET)).code();
            assertThat(code).as(item).isEqualTo(switch (item) {
                case "quota" -> 2009;
                case "rotate" -> 2003;
                default -> 2006;
            });
            assertThat(calls.get()).as(item).isEqualTo(item.equals("retry") ? 3 : 1);
            assertThat(active()).isZero();
        }
        assertThat(states).hasSize(6).containsOnly("FAILED");
        assertThrows(ModelException.class, () -> service.chat(model, INPUT, Duration.ZERO));
        assertThrows(ModelException.class, () -> service.embed(model, List.of("wrong type"), BUDGET));
        assertThrows(ModelException.class, () -> service.chat(model, List.of(new Message("tool", "no")), BUDGET));
        assertThat(states).hasSize(6);
    }

    @Test
    void cancellationReleasesCapacityAndDoesNotBlockAnotherConnection() throws Exception {
        scenario = "slow";
        var first = new CountDownLatch(1);
        var subscription = new AtomicReference<Flow.Subscription>();
        var error = new AtomicReference<Throwable>();
        service.stream(model, INPUT, BUDGET).subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription s) { subscription.set(s); s.request(1); }
            public void onNext(Chunk item) { first.countDown(); }
            public void onError(Throwable t) { error.set(t); first.countDown(); }
            public void onComplete() { error.set(new AssertionError("Unexpected completion")); }
        });
        try {
            assertThat(first.await(12, TimeUnit.SECONDS)).isTrue();
            assertThat(error.get()).isNull();
            assertThat(active()).isOne();
            assertThat(assertThrows(ModelException.class, () -> service.chat(model, INPUT, BUDGET)).code())
                    .isEqualTo(2005);
            assertThat(service.chat(other, INPUT, BUDGET).text()).isEqualTo("ok");
        } finally {
            subscription.get().cancel();
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (active() > 0 && System.nanoTime() < until) Thread.sleep(10);
        assertThat(active()).isZero();
        assertThat(states).containsExactly("SUCCEEDED", "CANCELLED");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(error.get()).isNull();
    }

    private double active() { return registry.get("model.calls.active").gauge().value(); }

    @Test
    void embeddingCancellationStopsTransportAndReleasesCapacityWithoutRetry() throws Exception {
        scenario = "vector";
        var before = service.prepareEmbedding(model, List.of("x"), BUDGET);
        before.cancel();
        assertThrows(java.util.concurrent.CancellationException.class, before::execute);
        assertThrows(IllegalStateException.class, before::execute);
        assertThat(calls.get()).isZero();
        var call = service.prepareEmbedding(model, List.of("y"), BUDGET);
        var caught = new AtomicReference<Throwable>();
        Thread worker = Thread.startVirtualThread(() -> {
            try { call.execute(); } catch (RuntimeException error) { caught.set(error); }
        });
        assertThat(vectorReceived.await(8, TimeUnit.SECONDS)).isTrue();
        assertThat(service.checkEmbeddingModel(model).available()).isFalse();
        call.cancel();
        assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
        assertThat(caught.get()).isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(service.checkEmbeddingModel(model).available()).isTrue();
        assertThat(states).containsExactly("CANCELLED");
        assertThat(calls.get()).isOne();
        assertThat(active()).isZero();
    }

    private class Records implements ModelCallRepository {
        public void start(UUID id, UUID requestId, short attempt, UUID owner, UUID modelId,
                long providerVersion, long modelVersion, boolean streaming) {}
        public int finish(UUID id, String status, boolean unknown, Instant endTime, Long firstMs,
                long durationMs, Long inputTokens, Long outputTokens, Integer error) {
            states.add(status);
            return 1;
        }
        public int interruptUnfinished(Instant now) { return 0; }
    }
}
