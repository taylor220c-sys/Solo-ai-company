package local.agent.agent.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import local.agent.agent.api.AgentException;
import local.agent.agent.api.AgentGateway.Chunk;
import local.agent.agent.api.AgentGateway.Pair;
import local.agent.agent.api.AgentGateway.Source;
import local.agent.agent.repository.AgentRunRepository;
import local.agent.knowledge.api.KnowledgeGateway;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import local.agent.model.api.ModelGateway.ChatLimits;
import local.agent.model.api.ModelGateway.Message;
import local.agent.platform.api.UserIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentStreamTest implements Flow.Subscriber<Chunk>, Flow.Subscription, AgentRunRepository {
    private final UUID turn = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private AgentService.Detail config = new AgentService.Detail(UUID.randomUUID(), "a", UUID.randomUUID(),
            true, 2, 1, Instant.now(), "system", null, null);
    private final List<Chunk> received = new ArrayList<>();
    private final List<String> states = new ArrayList<>();
    private Flow.Subscriber<? super ModelGateway.Chunk> upstream;
    private Flow.Subscription subscription;
    private int requested;
    private int cancellations;
    private int completions;
    private Long input;
    private Long output;
    private Integer failure;
    private boolean remoteUnknown;
    private int finishAttempts;
    private int transientFailures;

    private final TransactionTemplate tx = new TransactionTemplate() {
        @Override public <T> T execute(TransactionCallback<T> work) { return work.doInTransaction(null); }
    };

    private void begin() {
        var stream = new AgentStream(turn, owner, config, subscriber -> {
            upstream = subscriber;
            subscriber.onSubscribe(this);
        }, null, this, tx, System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
        assertThat(states).isEmpty();
        stream.subscribe(this);
        assertThat(states).containsExactly("RUNNING");
        assertThat(requested).isZero();
        subscription.request(1);
        assertThat(requested).isOne();
    }

    @Test
    void transfersTheOriginalIdentityDemandAndSourcesAcrossRetrievalAndChat() throws Exception {
        var ready = new CountDownLatch(1);
        var actor = new AtomicReference<String>();
        var sources = List.of(new Source(1, "文档.md", 7));
        var retrieval = new AgentStream.Retrieval(() -> new KnowledgeGateway.Search() {
            public KnowledgeGateway.Result execute() {
                actor.set(SecurityContextHolder.getContext().getAuthentication().getName());
                return new KnowledgeGateway.Result(1, List.of());
            }
            public void cancel() { throw new AssertionError(); }
        }, result -> new AgentStream.Chat(() -> reader -> {
            upstream = reader;
            reader.onSubscribe(this);
            ready.countDown();
        }, sources));
        config = new AgentService.Detail(config.id(), config.name(), config.modelId(), true, 3, 2,
                config.createdAt(), config.systemPrompt(), UUID.randomUUID(), UUID.randomUUID());
        AgentStream stream;
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of()));
            stream = new AgentStream(turn, owner, config, null, retrieval, this, tx,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
        } finally {
            SecurityContextHolder.clearContext();
        }
        stream.subscribe(this);
        subscription.request(2);
        assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(actor.get()).isEqualTo("alice");
        assertThat(requested).isEqualTo(2);
        upstream.onNext(new ModelGateway.Chunk("答", false, null));
        upstream.onNext(new ModelGateway.Chunk("", true, new ModelGateway.Usage(5L, 1L)));
        upstream.onComplete();
        assertThat(states).containsExactly("RUNNING", "SUCCEEDED");
        assertThat(received).containsExactly(new Chunk("答", false), new Chunk("", true, sources));
        assertThat(completions).isOne();
    }

    @Test
    void cancellationBeforeFirstDemandNeverStartsRetrieval() {
        var retrieval = new AgentStream.Retrieval(() -> { throw new AssertionError(); },
                result -> { throw new AssertionError(); });
        new AgentStream(turn, owner, config, null, retrieval, this, tx,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10)).subscribe(this);
        subscription.cancel();
        subscription.request(1);
        assertThat(states).containsExactly("RUNNING", "CANCELLED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationDuringSearchOrFinalVerificationSuppressesLateChat(boolean duringSearch) throws Exception {
        var worker = new AtomicReference<Thread>();
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var chats = new AtomicInteger();
        Runnable block = () -> {
            worker.set(Thread.currentThread());
            started.countDown();
            try {
                if (!resume.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("blocked");
            } catch (InterruptedException interruption) {
                throw new IllegalStateException(interruption);
            }
        };
        var retrieval = new AgentStream.Retrieval(() -> new KnowledgeGateway.Search() {
            public KnowledgeGateway.Result execute() {
                if (duringSearch) block.run();
                return new KnowledgeGateway.Result(4, List.of());
            }
            public void cancel() {
                cancellations++;
                resume.countDown();
            }
        }, result -> {
            if (!duringSearch) block.run();
            return new AgentStream.Chat(() -> {
                chats.incrementAndGet();
                return reader -> reader.onSubscribe(this);
            }, List.of());
        });
        new AgentStream(turn, owner, config, null, retrieval, this, tx,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10)).subscribe(this);
        assertThat(worker.get()).isNull();
        subscription.request(1);
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.get().isVirtual()).isTrue();
        subscription.cancel();
        subscription.cancel();
        worker.get().join(2000);
        assertThat(worker.get().isAlive()).isFalse();
        assertThat(cancellations).isOne();
        assertThat(chats).hasValue(0);
        assertThat(states).containsExactly("RUNNING", "CANCELLED");
        assertThat(received).isEmpty();
        assertThat(failure).isNull();
    }

    @Test
    void validatesActorAndTextBeforeUsingTheModelOrWritingConfiguration() {
        var admin = new AgentService(() -> new UserIdentity(owner, "admin", "ADMIN", false),
                null, null, null, null, null, null, 4);
        for (String name : List.of(" ", "a\nb", "\tbad", "😀".repeat(65), "\ud800")) {
            assertThat(assertThrows(AgentException.class,
                    () -> admin.create(name, config.modelId(), "正文", null)).code()).isEqualTo(3000);
        }
        for (String prompt : List.of("  ", "\0", "\udc00", "😀😀x")) {
            assertThat(assertThrows(AgentException.class,
                    () -> admin.create("a", config.modelId(), prompt, null)).code()).isEqualTo(3000);
        }
        var user = new AgentService(() -> new UserIdentity(owner, "alice", "USER", false),
                null, null, null, null, null, null, 4);
        assertThat(assertThrows(AgentException.class, () -> user.detail(config.id())).code()).isEqualTo(1004);
        assertThat(assertThrows(AgentException.class, () -> user.options(Integer.MAX_VALUE, 100)).code())
                .isEqualTo(1000);
        var temporary = new AgentService(() -> new UserIdentity(owner, "alice", "USER", true),
                null, null, null, null, null, null, 4);
        assertThat(assertThrows(AgentException.class, () -> temporary.options(1, 20)).code()).isEqualTo(1005);
    }

    @Test
    void takesOnlyRecentWholePairsAndReservesTheCurrentInput() {
        var history = List.of(new Pair("三", "😀"), new Pair("二", "答"), new Pair("一", "答"));
        var expected = List.of(new Message("system", "s"), new Message("user", "二"),
                new Message("assistant", "答"), new Message("user", "三"), new Message("assistant", "😀"),
                new Message("user", "u"));
        assertThat(AgentService.messages("s", history, "u", new ChatLimits(8, 7))).isEqualTo(expected);
        assertThat(AgentService.messages("s", history, "u", new ChatLimits(7, 99))).isEqualTo(expected);
        assertThat(AgentService.messages("s", history, "u", new ChatLimits(8, 4)))
                .containsExactly(expected.getFirst(), expected.getLast());
        for (ChatLimits limits : List.of(new ChatLimits(1, 10), new ChatLimits(4, 1))) {
            assertThrows(AgentException.class, () -> AgentService.messages("s", history, "u", limits));
        }
    }

    @Test
    void requiresBothFinalUsageChunkAndCompletionAndPersistsBeforeNotifying() {
        begin();
        upstream.onNext(new ModelGateway.Chunk("回答", false, null));
        assertThat(requested).isOne();
        subscription.request(1);
        upstream.onNext(new ModelGateway.Chunk("", true, new ModelGateway.Usage(2L, 3L)));
        assertThat(received).containsExactly(new Chunk("回答", false), new Chunk("", true));
        assertThat(states).containsExactly("RUNNING");
        upstream.onComplete();
        subscription.cancel();
        assertThat(completions).isOne();
        assertThat(failure).isNull();
        assertThat(input).isEqualTo(2L);
        assertThat(output).isEqualTo(3L);
        assertThat(states).containsExactly("RUNNING", "SUCCEEDED");
    }

    @Test
    void retriesOnlyTheLocalStateChangeAndNeverReportsSuccessWhenItCannotBeSaved() {
        transientFailures = 2;
        begin();
        upstream.onNext(new ModelGateway.Chunk("原文", false, null));
        subscription.request(1);
        upstream.onNext(new ModelGateway.Chunk("", true, new ModelGateway.Usage(3L, 1L)));
        upstream.onComplete();
        assertThat(finishAttempts).isEqualTo(2);
        assertThat(states).containsExactly("RUNNING");
        assertThat(failure).isEqualTo(1099);
        assertThat(completions).isZero();
    }

    @Test
    void cancelDoesNotRelyOnAnyFurtherSignalAndIgnoresLateSignals() {
        begin();
        upstream.onNext(new ModelGateway.Chunk("部分", false, null));
        subscription.cancel();
        subscription.cancel();
        assertThat(cancellations).isOne();
        assertThat(states).containsExactly("RUNNING", "CANCELLED");
        assertThat(remoteUnknown).isTrue();
        upstream.onNext(new ModelGateway.Chunk("迟到", false, null));
        upstream.onComplete();
        upstream.onError(new ModelException(2013));
        assertThat(failure).isNull();
        assertThat(completions).isZero();
        assertThat(received).containsExactly(new Chunk("部分", false));
        assertThat(states).hasSize(2);
    }

    @Test
    void rejectsIncompleteResponses() {
        begin();
        upstream.onNext(new ModelGateway.Chunk("incomplete", false, null));
        upstream.onComplete();
        assertThat(failure).isEqualTo(3012);
        assertThat(remoteUnknown).isTrue();
        assertThat(states).containsExactly("RUNNING", "FAILED");
    }

    @Test
    void keepsOnlyTheStorablePrefixAndStopsTheModel() {
        begin();
        upstream.onNext(new ModelGateway.Chunk("好😀\0bad", false, null));
        assertThat(received).containsExactly(new Chunk("好😀", false));
        subscription.request(1);
        assertThat(cancellations).isOne();
        assertThat(failure).isEqualTo(3010);
        assertThat(states).containsExactly("RUNNING", "FAILED");
    }

    @Test
    void rejectsWhitespaceOnlyEvenWithUsageAndCompletion() {
        begin();
        upstream.onNext(new ModelGateway.Chunk(" \n", false, null));
        subscription.request(1);
        upstream.onNext(new ModelGateway.Chunk("", true, new ModelGateway.Usage(null, null)));
        upstream.onComplete();
        assertThat(failure).isEqualTo(3010);
        assertThat(states).containsExactly("RUNNING", "FAILED");
    }

    @ParameterizedTest
    @CsvSource({"2001,3004", "2003,3004", "2004,3004", "2005,4004", "2006,3006", "2007,3007",
            "2008,3008", "2009,3009", "2010,3010", "2011,3011", "2012,4005", "2013,3012"})
    void translatesFailureWithoutExposingTheModelException(int modelCode, int expected) {
        begin();
        upstream.onError(new ModelException(modelCode));
        assertThat(failure).isEqualTo(expected);
        assertThat(remoteUnknown).isEqualTo(modelCode == 2012 || modelCode == 2013);
        assertThat(states).containsExactly("RUNNING", modelCode == 2012 ? "TIMED_OUT" : "FAILED");
    }

    @Override public void onSubscribe(Flow.Subscription value) { subscription = value; }
    @Override public void onNext(Chunk chunk) { received.add(chunk); }
    @Override public void onError(Throwable error) { failure = ((AgentException) error).code(); }
    @Override public void onComplete() {
        assertThat(states.getLast()).isEqualTo("SUCCEEDED");
        completions++;
    }

    @Override public void request(long count) { requested += (int) count; }
    @Override public void cancel() { cancellations++; }

    @Override public void start(UUID id, UUID agentId, UUID ownerId, long revision, UUID modelId, String prompt,
            UUID baseId, UUID spaceId) {
        assertThat(baseId).isEqualTo(config.knowledgeBaseId());
        assertThat(spaceId).isEqualTo(config.knowledgeSpaceId());
        assertThat(id).isEqualTo(turn);
        assertThat(ownerId).isEqualTo(owner);
        assertThat(agentId).isEqualTo(config.id());
        assertThat(revision).isEqualTo(config.revision());
        assertThat(modelId).isEqualTo(config.modelId());
        assertThat(prompt).isEqualTo(config.systemPrompt());
        states.add("RUNNING");
    }

    @Override public int finish(UUID id, UUID ownerId, String status, boolean unknown,
            Instant endTime, long durationMs, Long inputTokens, Long outputTokens, Integer error) {
        assertThat(id).isEqualTo(turn);
        assertThat(ownerId).isEqualTo(owner);
        if (++finishAttempts <= transientFailures) throw new IllegalStateException("Database unavailable");
        states.add(status);
        remoteUnknown = unknown;
        input = inputTokens;
        output = outputTokens;
        return 1;
    }

    @Override public int interruptUnfinished(Instant now) { throw new AssertionError(); }
}
