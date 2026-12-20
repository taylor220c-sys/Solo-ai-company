package local.agent.agent.service;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import local.agent.agent.api.AgentException;
import local.agent.agent.api.AgentGateway.Chunk;
import local.agent.agent.repository.AgentRunRepository;
import local.agent.model.api.ModelGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/** One agent execution. Forward demand directly and record only the configuration and outcome. */
final class AgentStream implements Flow.Publisher<Chunk>, Flow.Subscriber<ModelGateway.Chunk>, Flow.Subscription {
    private static final Logger log = LoggerFactory.getLogger(AgentStream.class);
    private final UUID id;
    private final UUID owner;
    private final AgentService.Detail config;
    private final Flow.Publisher<ModelGateway.Chunk> source;
    private final AgentRunRepository runs;
    private final TransactionTemplate transaction;
    private final long deadline;
    private final AtomicBoolean subscribed = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    private Flow.Subscriber<? super Chunk> reader;
    private Flow.Subscription upstream;
    private long started;
    private volatile boolean invalid;
    private volatile ModelGateway.Usage usage;
    private boolean hasText;
    private boolean finished;

    AgentStream(UUID id, UUID owner, AgentService.Detail config, Flow.Publisher<ModelGateway.Chunk> source,
            AgentRunRepository runs, TransactionTemplate transaction, long deadline) {
        this.id = id;
        this.owner = owner;
        this.config = config;
        this.source = source;
        this.runs = runs;
        this.transaction = transaction;
        this.deadline = deadline;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super Chunk> subscriber) {
        if (!subscribed.compareAndSet(false, true)) {
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long n) {}
                public void cancel() {}
            });
            subscriber.onError(new IllegalStateException("This stream already has a reader"));
            return;
        }
        reader = subscriber;
        started = System.nanoTime();
        try {
            transaction.executeWithoutResult(tx -> runs.start(id, config.id(), owner,
                    config.revision(), config.modelId(), config.systemPrompt()));
        } catch (RuntimeException failure) {
            ended.set(true);
            reader.onSubscribe(this);
            reader.onError(new AgentException(1099));
            return;
        }
        source.subscribe(this);
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        upstream = subscription;
        reader.onSubscribe(this);
    }

    @Override
    public void request(long count) {
        if (ended.get()) return;
        if (invalid) finish(3010, true);
        else upstream.request(count);
    }

    @Override
    public void cancel() {
        // Cancellation is best effort and the model may never send a terminal signal.
        finish(4006, true);
    }

    @Override
    public void onNext(ModelGateway.Chunk item) {
        if (ended.get() || invalid) return;
        if (item.finished()) {
            usage = item.usage();
            finished = true;
            reader.onNext(new Chunk("", true));
            return;
        }
        String text = item.text();
        int n = AgentService.validLength(text);
        // Deliver the valid prefix, even when empty. The next request from the writer
        // closes the stream without starting a database transaction on the SDK thread.
        invalid = n != text.length();
        String prefix = text.substring(0, n);
        hasText |= !prefix.isBlank();
        reader.onNext(new Chunk(prefix, false));
    }

    @Override
    public void onComplete() {
        if (!finished) finish(3012, false);
        else if (!hasText || invalid) finish(3010, false);
        else finish(null, false);
    }

    @Override
    public void onError(Throwable error) {
        finish(invalid ? 3010 : AgentService.translate(error).code(), false);
    }

    private void finish(Integer code, boolean stop) {
        if (!ended.compareAndSet(false, true)) return;
        if (stop) upstream.cancel();
        String status = switch (code) {
            case null -> "SUCCEEDED";
            case 4005 -> "TIMED_OUT";
            case 4006 -> "CANCELLED";
            default -> "FAILED";
        };
        boolean unknown = stop || Integer.valueOf(3012).equals(code) || Integer.valueOf(4005).equals(code)
                || Integer.valueOf(1099).equals(code);
        boolean interrupted = Thread.interrupted();
        boolean saved;
        try {
            saved = persist(status, unknown, code);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (Integer.valueOf(4006).equals(code)) return;
        if (!saved) reader.onError(new AgentException(1099));
        else if (code == null) reader.onComplete();
        else reader.onError(new AgentException(code));
    }

    private boolean persist(String status, boolean unknown, Integer error) {
        var end = Instant.now();
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var tokens = usage;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return transaction.execute(tx -> runs.finish(id, owner, status, unknown, end, elapsed,
                        tokens == null ? null : tokens.inputTokens(),
                        tokens == null ? null : tokens.outputTokens(), error)) == 1;
            } catch (RuntimeException failure) {
                log.error("Could not save agent run {} ({})", id, failure.getClass().getSimpleName());
                if (deadline - System.nanoTime() <= 0) break;
            }
        }
        return false;
    }
}
