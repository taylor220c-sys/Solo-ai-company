package local.agent.model.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import local.agent.model.integration.OpenAiTransport;
import local.agent.model.integration.OpenAiTransport.Failure;
import local.agent.model.integration.OpenAiTransport.Output;
import local.agent.model.repository.ModelCallRepository;
import local.agent.model.service.ModelConfigService.Target;
import local.agent.platform.api.CurrentUser;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication
public class ModelCallService implements ModelGateway {
    private final CurrentUser current;
    private final ModelConfigService configs;
    private final ModelCallRepository calls;
    private final CallSettings settings;
    private final CallLimits limits;
    private final Semaphore streams;
    private final TransactionTemplate transaction;
    private final MeterRegistry metrics;

    ModelCallService(CurrentUser current, ModelConfigService configs, ModelCallRepository calls,
            CallSettings settings, TransactionTemplate transaction, MeterRegistry metrics) {
        this.current = current;
        this.configs = configs;
        this.calls = calls;
        this.settings = settings;
        this.transaction = transaction;
        this.metrics = metrics;
        limits = new CallLimits(settings);
        streams = new Semaphore(settings.global());
        metrics.gauge("model.calls.active", limits, CallLimits::active);
    }

    // Complete recovery before the web server accepts new model calls.
    @PostConstruct
    void recover() {
        transaction.executeWithoutResult(tx -> calls.interruptUnfinished(Instant.now()));
    }

    public record TestResult(UUID requestId, long durationMs, int attempts, Long inputTokens,
            Long outputTokens, Integer dimension) {}

    private record Completed(UUID requestId, short attempts, Output output) {
        Usage usage() {
            return attempts == 1 ? new Usage(output.inputTokens(), output.outputTokens()) : new Usage(null, null);
        }
    }

    public TestResult test(UUID modelId, long version, long providerVersion) {
        long start = System.nanoTime();
        long deadline = deadline(settings.total());
        var owner = authorized(true);
        Target target = configs.resolve(modelId);
        if (version != target.version() || providerVersion != target.providerVersion()) {
            throw new ModelException(2003);
        }
        boolean chat = target.kind().equals("CHAT");
        var result = invoke(modelId, owner, target, chat ? List.of(new Message("user", "Reply OK.")) : null,
                chat ? null : List.of("OK"), null, deadline);
        // A failed attempt can still consume quota. Missing usage must not be counted as zero.
        return new TestResult(result.requestId(), elapsed(start), result.attempts(),
                result.usage().inputTokens(), result.usage().outputTokens(),
                chat ? null : result.output().vectors().getFirst().length);
    }

    @Override
    public ChatLimits checkChatModel(UUID modelId) {
        authorized(false);
        target(modelId, "CHAT");
        return new ChatLimits(settings.maxItems(), settings.maxCharacters());
    }

    @Override
    public Reply chat(UUID id, List<Message> messages, Duration remaining) {
        long deadline = deadline(remaining);
        var owner = authorized(false);
        var result = invoke(id, owner, target(id, "CHAT"), checkMessages(messages), null, null, deadline);
        return new Reply(result.output().text(), result.usage());
    }

    @Override
    public Flow.Publisher<Chunk> stream(UUID id, List<Message> messages, Duration remaining) {
        long deadline = deadline(remaining);
        var owner = authorized(false);
        var input = checkMessages(messages);
        return new ModelStream(deadline, streams, stream -> {
            if (!owner.equals(authorized(false))) throw new ModelException(1004);
            var result = invoke(id, owner, target(id, "CHAT"), input, null, stream, deadline);
            stream.send(new Chunk("", true, result.usage()));
        });
    }

    @Override
    public Vectors embed(UUID id, List<String> texts, Duration remaining) {
        return prepareEmbedding(id, texts, remaining).execute();
    }

    @Override
    public EmbeddingLimits checkEmbeddingModel(UUID id) {
        var owner = authorized(false);
        var target = target(id, "EMBEDDING");
        return new EmbeddingLimits(settings.maxItems(), settings.maxCharacters(),
                limits.available(target.providerId(), owner));
    }

    @Override
    public EmbeddingCall prepareEmbedding(UUID id, List<String> texts, Duration remaining) {
        long deadline = deadline(remaining);
        var owner = authorized(false);
        if (texts == null || texts.isEmpty() || texts.size() > settings.maxItems()
                || texts.stream().anyMatch(t -> t == null || t.isBlank())
                || texts.stream().mapToLong(String::length).sum() > settings.maxCharacters()) {
            throw new ModelException(2000);
        }
        var input = List.copyOf(texts);
        class Embedding extends CallControl implements EmbeddingCall {
            private boolean started;

            @Override
            public Vectors execute() {
                synchronized (this) {
                    if (started) throw new IllegalStateException("Embedding call already started");
                    started = true;
                }
                if (cancelled()) throw new CancellationException();
                if (!owner.equals(authorized(false))) throw new ModelException(1004);
                var result = invoke(id, owner, target(id, "EMBEDDING"), null, input, this, deadline);
                return new Vectors(result.output().vectors(), result.usage());
            }
        }
        return new Embedding();
    }

    private List<Message> checkMessages(List<Message> messages) {
        if (messages == null || messages.isEmpty() || messages.size() > settings.maxItems()) {
            throw new ModelException(2000);
        }
        long size = 0;
        for (Message item : messages) {
            if (item == null || item.role() == null || !Set.of("user", "assistant", "system").contains(item.role())
                    || item.text() == null || item.text().isBlank()
                    || (size += item.text().length()) > settings.maxCharacters()) {
                throw new ModelException(2000);
            }
        }
        return List.copyOf(messages);
    }

    private Target target(UUID id, String kind) {
        var target = configs.resolve(id);
        if (!target.kind().equals(kind)) throw new ModelException(2000);
        return target;
    }

    private UUID authorized(boolean admin) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Model calls must run outside a transaction");
        }
        var actor = current.active().orElseThrow(() -> new ModelException(1002));
        if (actor.mustChangePassword()) throw new ModelException(1005);
        if (admin && !actor.role().equals("ADMIN")) throw new ModelException(1004);
        return actor.id();
    }

    private Completed invoke(UUID modelId, UUID owner, Target target, List<Message> messages,
            List<String> texts, CallControl control, long deadline) {
        UUID request = UUID.randomUUID();
        for (short attempt = 1; ; attempt++) {
            if (attempt > 1) {
                if (!owner.equals(authorized(false))) throw new ModelException(1004);
                var fresh = configs.resolve(modelId);
                if (target.version() != fresh.version() || target.providerVersion() != fresh.providerVersion()) {
                    throw new ModelException(2003);
                }
            }
            if (cancelled(control)) throw new CancellationException();
            remaining(deadline);
            var record = new Attempt();
            // Only report a capacity rejection as pre-dispatch if no request has been sent.
            try {
                limits.acquire(target.providerId(), owner);
            } catch (ModelException busy) {
                if (attempt > 1 && texts != null) throw new ModelException(2011);
                throw busy;
            }
            try {
                short number = attempt;
                transaction.executeWithoutResult(tx -> calls.start(record.id, request, number, owner, modelId,
                        target.providerVersion(), target.version(), control instanceof ModelStream));
                record.execute(target, messages, texts, control, deadline);
            } finally {
                limits.release(target.providerId(), owner);
            }
            if (record.result != null) return new Completed(request, attempt, record.result);
            Failure failure = record.failure;
            if (!failure.retryable() || failure.remoteUnknown() || record.firstMs != null
                    || attempt >= settings.maxAttempts()) throw new ModelException(failure.code());
            long base = settings.backoff().toMillis() << (attempt - 1);
            var delay = Duration.ofMillis(ThreadLocalRandom.current().nextLong(base / 2, base + 1));
            if (failure.retryAfter().compareTo(delay) > 0) delay = failure.retryAfter();
            if (delay.compareTo(remaining(deadline)) >= 0) throw new ModelException(failure.code());
            try {
                if (control == null) Thread.sleep(delay);
                else control.delay(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            }
        }
    }

    private final class Attempt {
        final UUID id = UUID.randomUUID();
        volatile Long firstMs;
        Failure failure;
        Output result;

        void execute(Target target, List<Message> messages, List<String> texts, CallControl control, long deadline) {
            long start = System.nanoTime();
            String status = "FAILED";
            Integer code = null;
            boolean unknown = false;
            try {
                var timeout = remaining(deadline);
                if (timeout.compareTo(settings.attempt()) > 0) timeout = settings.attempt();
                try (var transport = new OpenAiTransport(target.baseUrl(), target.apiKey(), target.remoteModel(),
                        settings.connect(), settings.response(), settings.idle(), timeout, settings.maxResponseBytes())) {
                    if (control != null) control.attach(transport);
                    if (texts != null) {
                        result = transport.embed(texts);
                    } else {
                        result = transport.chat(messages, control instanceof ModelStream stream ? text -> {
                            if (firstMs == null) firstMs = elapsed(start);
                            stream.send(new Chunk(text, false, null));
                        } : null);
                    }
                    if (cancelled(control)) throw new CancellationException();
                    if (firstMs == null) firstMs = elapsed(start);
                }
                status = "SUCCEEDED";
            } catch (RuntimeException e) {
                if (cancelled(control) || e instanceof CancellationException) {
                    status = "CANCELLED";
                    unknown = true;
                    throw new CancellationException();
                }
                if (e instanceof Failure f) {
                    failure = f;
                    code = f.code();
                    unknown = f.remoteUnknown();
                    if (code == 2012) status = "TIMED_OUT";
                } else if (e instanceof ModelException problem) {
                    code = problem.code();
                    if (code == 2012) status = "TIMED_OUT";
                    throw problem;
                } else {
                    code = 2013;
                    unknown = true;
                    throw new ModelException(2013);
                }
            } finally {
                finish(start, status, unknown, code);
            }
        }

        void finish(long start, String status, boolean unknown, Integer error) {
            long millis = elapsed(start);
            boolean interrupted = Thread.interrupted();
            try {
                transaction.executeWithoutResult(tx -> {
                    if (calls.finish(id, status, unknown, Instant.now(), firstMs, millis,
                            result == null ? null : result.inputTokens(),
                            result == null ? null : result.outputTokens(), error) != 1) {
                        throw new IllegalStateException("Model attempt already finalized");
                    }
                });
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            metrics.timer("model.calls.duration", "status", status).record(millis, TimeUnit.MILLISECONDS);
            if (firstMs != null) metrics.timer("model.calls.first").record(firstMs, TimeUnit.MILLISECONDS);
            if (Integer.valueOf(2006).equals(error)) metrics.counter("model.calls.limited").increment();
        }
    }

    private static boolean cancelled(CallControl stream) {
        return Thread.currentThread().isInterrupted() || stream != null && stream.cancelled();
    }

    private long deadline(Duration remaining) {
        if (remaining == null || !remaining.isPositive()) throw new ModelException(2012);
        return System.nanoTime() + (remaining.compareTo(settings.total()) > 0 ? settings.total() : remaining).toNanos();
    }

    private static Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos < 1_000_000) throw new ModelException(2012);
        return Duration.ofNanos(nanos);
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
