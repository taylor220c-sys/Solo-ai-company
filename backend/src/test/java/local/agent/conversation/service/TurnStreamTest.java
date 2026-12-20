package local.agent.conversation.service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import local.agent.agent.api.AgentGateway.Chunk;
import local.agent.agent.api.AgentGateway.Source;
import local.agent.agent.api.AgentException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class TurnStreamTest implements TurnStream.Output {
    private final List<String> events = new ArrayList<>();
    private final AtomicInteger saved = new AtomicInteger();
    private final AtomicInteger releases = new AtomicInteger();
    private final AtomicInteger cancelled = new AtomicInteger();
    private final CountDownLatch committed = new CountDownLatch(1);
    private volatile int code;
    private volatile String reply;
    private volatile List<ConversationService.Source> savedSources;
    private TurnStream.Done done;
    private volatile Thread savingThread;
    private volatile Thread cancellingThread;
    private int demand;

    private TurnStream stream(long totalMs, long writeMs, Consumer<Flow.Subscriber<? super Chunk>> step) {
        var settings = new ConversationSettings(65536, 8192, 4, 8, Duration.ofMillis(20),
                Duration.ofMillis(writeMs), 20, 2, Duration.ofMillis(totalMs));
        var start = new TurnStream.Start(UUID.randomUUID(), 1L, UUID.randomUUID());
        return new TurnStream(start, settings, System.nanoTime(), reader -> reader.onSubscribe(new Flow.Subscription() {
            public void request(long n) {
                assertThat(n).isOne();
                demand++;
                step.accept(reader);
            }
            public void cancel() {
                cancellingThread = Thread.currentThread();
                cancelled.incrementAndGet();
            }
        }), (answer, failure) -> {
            savingThread = Thread.currentThread();
            reply = answer.text();
            savedSources = answer.sources();
            code = failure == null ? 200 : failure.code();
            saved.incrementAndGet();
            committed.countDown();
        }, releases::incrementAndGet).monitor();
    }

    @Override
    public void event(String name, Object data) {
        if ("done".equals(name) || "error".equals(name)) assertThat(saved).hasValue(1);
        if (data instanceof TurnStream.Done success) done = success;
        events.add(name);
    }

    @Override
    public void heartbeat() {}

    @Test
    void finalChunkRequiresAnotherRequestAndCompletion() {
        var turn = stream(3000, 2000, sub -> {
            if (demand == 1) sub.onNext(new Chunk("你好🌏", false));
            else {
                sub.onNext(new Chunk("", true));
                sub.onComplete();
                sub.onError(new AgentException(3012));
            }
        });
        turn.writeTo(this);
        assertThat(reply).isEqualTo("你好🌏");
        assertThat(done.sources()).isEmpty();
        assertThat(savedSources).isEmpty();
        assertThat(demand).isEqualTo(2);
        assertThat(events).containsExactly("start", "delta", "done");
        assertThat(code).isEqualTo(200);
        assertThat(cancelled).hasValue(0);
        assertThat(releases).hasValue(1);
    }

    @Test
    void successfulTurnSavesOnlyFinalMetadataAndSendsItWithDone() {
        var turn = stream(3000, 2000, sub -> {
            if (demand == 1) sub.onNext(new Chunk("答", false));
            else {
                sub.onNext(new Chunk("", true, List.of(new Source(1, "服务.md", 9), new Source(2, "工具.txt", 4))));
                sub.onComplete();
            }
        });
        turn.writeTo(this);
        assertThat(events).containsExactly("start", "delta", "done");
        assertThat(savedSources).containsExactly(new ConversationService.Source(1, "服务.md", 9),
                new ConversationService.Source(2, "工具.txt", 4));
        assertThat(done.sources()).isEqualTo(savedSources);
    }

    @Test
    void failedCompletionCannotPersistSourcesOrEmitDone() {
        var turn = stream(3000, 2000, sub -> {
            if (demand == 1) sub.onNext(new Chunk("部分", false));
            else {
                sub.onNext(new Chunk("", true, List.of(new Source(1, "服务.md", 9))));
                sub.onError(new AgentException(1099));
            }
        });
        turn.writeTo(this);
        assertThat(events).containsExactly("start", "delta", "error");
        assertThat(reply).isEqualTo("部分");
        assertThat(savedSources).isEmpty();
        assertThat(done).isNull();
    }

    @Test
    void refusesIncompleteSuccessAndPreservesPartialText() {
        var turn = stream(3000, 2000, sub -> {
            sub.onNext(new Chunk("甲", false));
            sub.onComplete();
        });
        turn.writeTo(this);
        assertThat(code).isEqualTo(3010);
        assertThat(reply).isEqualTo("甲");
        assertThat(events).containsExactly("start", "delta", "error");
    }

    @Test
    void neverSplitsASurrogatePairWhenEnforcingTheLimit() {
        var turn = stream(3000, 2000, sub -> sub.onNext(new Chunk("123🌏", false)));
        turn.writeTo(this);
        assertThat(reply).isEqualTo("123");
        assertThat(code).isEqualTo(4009);
        assertThat(cancelled).hasValue(1);
        assertThat(events).containsExactly("start", "delta", "error");
    }

    @Test
    void disconnectWinsWithoutAnUpstreamCompletionSignal() {
        var turn = stream(3000, 2000, sub -> sub.onNext(new Chunk("已收到", false)));
        turn.writeTo(new TurnStream.Output() {
            public void event(String name, Object data) throws IOException {
                if (name.equals("delta")) throw new IOException();
            }
            public void heartbeat() {}
        });
        turn.onNext(new Chunk("迟到", false));
        turn.onComplete();
        assertThat(cancelled).hasValue(1);
        assertThat(code).isEqualTo(4006);
        assertThat(reply).isEqualTo("已收到");
        assertThat(saved).hasValue(1);
        assertThat(releases).hasValue(1);
    }

    @Test
    void cancellationAndBothFinalWritesSurviveAnInterruptedServletTask() throws Exception {
        var turn = stream(3000, 2000, sub -> sub.onNext(new Chunk("前缀", false)));
        var writer = Thread.startVirtualThread(() -> turn.writeTo(new TurnStream.Output() {
            public void event(String name, Object data) throws IOException {
                if (name.equals("delta")) {
                    Thread.currentThread().interrupt();
                    throw new IOException("disconnected");
                }
            }
            public void heartbeat() {}
        }));
        writer.join();
        assertThat(cancellingThread).isNotNull().isNotSameAs(writer);
        assertThat(savingThread).isSameAs(cancellingThread);
        assertThat(code).isEqualTo(4006);
        assertThat(reply).isEqualTo("前缀");
        assertThat(saved).hasValue(1);
        assertThat(releases).hasValue(1);
    }

    @Test
    void aBlockedWriterDoesNotDelaySavingOrCancelAndRetainsItsPermitUntilExit() throws Exception {
        var turn = stream(5000, 500, sub -> sub.onNext(new Chunk("答", false)));
        var resume = new CountDownLatch(1);
        var writer = Thread.startVirtualThread(() -> turn.writeTo(new TurnStream.Output() {
            public void event(String name, Object data) {
                if (!name.equals("delta")) return;
                while (resume.getCount() != 0) {
                    try {
                        resume.await();
                    } catch (InterruptedException ignored) {
                        // Model a write that stays blocked even after interruption.
                    }
                }
            }
            public void heartbeat() {}
        }));
        try {
            assertThat(committed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(code).isEqualTo(4005);
            assertThat(reply).isEqualTo("答");
            assertThat(cancelled).hasValue(1);
            assertThat(releases).hasValue(0);
        } finally {
            resume.countDown();
            writer.join();
        }
        assertThat(releases).hasValue(1);
        assertThat(saved).hasValue(1);
        assertThat(demand).isOne();
    }

    @Test
    void heartbeatsDoNotExtendTheGenerationDeadline() {
        stream(300, 1000, sub -> {}).writeTo(this);
        assertThat(code).isEqualTo(4005);
        assertThat(cancelled).hasValue(1);
        assertThat(events).containsExactly("start", "error");
    }

    @Test
    void failedDispatchDoesNotLeaveAnActiveTurn() throws Exception {
        var turn = stream(2000, 100, sub -> {});
        assertThat(committed.await(3, TimeUnit.SECONDS)).isTrue();
        turn.writeTo(this);
        for (int i = 0; i < 50 && releases.get() == 0; i++) Thread.sleep(10);
        assertThat(releases).hasValue(1);
        assertThat(events).isEmpty();
        assertThat(demand).isZero();
        assertThat(code).isEqualTo(4005);
    }
}
