package local.agent.conversation.service;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import local.agent.agent.api.AgentGateway;
import local.agent.conversation.service.ConversationService.Source;

/** One MVC writer, one outstanding request for data. Never do I/O while holding the monitor. */
public final class TurnStream implements Flow.Subscriber<AgentGateway.Chunk> {
    public record Start(UUID turnId, long turnNo, UUID clientRequestId) {}
    public record Delta(String text) {}
    public record Done(String status, List<Source> sources) {}
    record Reply(String text, List<Source> sources) {}
    public record Error(String status, int code, String message, boolean remoteUnknown) {}

    public interface Output {
        void event(String name, Object data) throws IOException;
        void heartbeat() throws IOException;
    }

    private final Start start;
    private final ConversationSettings settings;
    private final long deadline;
    private final Flow.Publisher<AgentGateway.Chunk> source;
    private final BiConsumer<Reply, ConversationException> save;
    private final Runnable release;
    private final StringBuilder reply = new StringBuilder();
    private Flow.Subscription subscription;
    private String pending;
    private boolean finalChunk;
    private List<Source> sources = List.of();
    private boolean ended;
    private ConversationException failure;
    private boolean settled;
    private boolean writeExpired;
    private boolean closed;
    private Thread writer;
    private long writeDeadline;

    TurnStream(Start start, ConversationSettings settings, long started, Flow.Publisher<AgentGateway.Chunk> source,
            BiConsumer<Reply, ConversationException> save, Runnable release) {
        this.start = start;
        this.settings = settings;
        this.deadline = started + settings.total().toNanos();
        this.source = source;
        this.save = save;
        this.release = release;
        writeDeadline = System.nanoTime() + settings.writeTimeout().toNanos();
    }

    TurnStream monitor() {
        Thread.startVirtualThread(this::watch);
        return this;
    }

    @Override
    public void onSubscribe(Flow.Subscription sub) {
        synchronized (this) {
            if (!settled && subscription == null) {
                subscription = sub;
                return;
            }
        }
        sub.cancel();
    }

    @Override
    public synchronized void onNext(AgentGateway.Chunk chunk) {
        if (settled || ended) return;
        if (finalChunk || pending != null) {
            onError(new ConversationException(3010));
            return;
        }
        if (chunk.finished()) {
            finalChunk = true;
            sources = chunk.sources().stream()
                    .map(s -> new Source(s.number(), s.documentName(), s.chunkNo())).toList();
            return;
        }
        var text = chunk.text();
        int remaining = settings.maxReplyCharacters() - reply.length();
        if (text.length() > remaining) {
            if (remaining > 0 && Character.isHighSurrogate(text.charAt(remaining - 1))) remaining--;
            text = text.substring(0, remaining);
            failure = new ConversationException(4009);
            ended = true;
        }
        reply.append(text);
        pending = text;
        notifyAll();
    }

    @Override
    public synchronized void onError(Throwable error) {
        if (settled || ended) return;
        failure = ConversationException.from(error);
        ended = true;
        notifyAll();
    }

    @Override
    public synchronized void onComplete() {
        if (settled || ended) return;
        if (!finalChunk || reply.toString().isBlank()) failure = new ConversationException(3010);
        ended = true;
        notifyAll();
    }

    public void writeTo(Output output) {
        synchronized (this) {
            if (settled || closed || writer != null) return;
            writer = Thread.currentThread();
        }
        try {
            write(output, "start", start);
            synchronized (this) {
                if (settled || writeExpired) return;
            }
            source.subscribe(this);
            boolean request = true;
            while (true) {
                Flow.Subscription sub;
                synchronized (this) {
                    if (settled || writeExpired) return;
                    sub = request && !ended ? subscription : null;
                }
                if (sub != null) sub.request(1);
                String text;
                synchronized (this) {
                    long left = deadline - System.nanoTime();
                    if (pending == null && !ended && !settled && left > 0) {
                        TimeUnit.NANOSECONDS.timedWait(this, Math.min(left, settings.heartbeat().toNanos()));
                    }
                    if (settled) return;
                    if (deadline - System.nanoTime() <= 0 && !ended) {
                        onError(new ConversationException(4005));
                    }
                    text = pending;
                    pending = null;
                    if (text == null && ended) break;
                }
                request = text != null;
                if (text == null) write(output, null, null);
                else if (!text.isEmpty()) write(output, "delta", new Delta(text));
            }
            if (finish(failure)) terminal(output, failure);
        } catch (IOException | InterruptedException disconnected) {
            finish(new ConversationException(4006));
        } catch (RuntimeException error) {
            var problem = ConversationException.from(error);
            if (finish(problem)) terminal(output, problem);
        } finally {
            close();
        }
    }

    private void terminal(Output output, ConversationException problem) {
        try {
            if (problem == null) write(output, "done", new Done("SUCCEEDED", sources));
            else write(output, "error", new Error(problem.outcome(), problem.code(),
                    problem.getMessage(), problem.remoteUnknown()));
        } catch (IOException ignored) {
            // The committed turn remains available by client request ID.
        }
    }

    private void write(Output out, String event, Object data) throws IOException {
        synchronized (this) {
            writeDeadline = System.nanoTime() + settings.writeTimeout().toNanos();
            notifyAll();
        }
        try {
            if (event == null) out.heartbeat();
            else out.event(event, data);
        } finally {
            synchronized (this) {
                writeDeadline = 0;
                notifyAll();
            }
        }
    }

    private boolean finish(ConversationException problem) {
        Flow.Subscription sub;
        String text;
        synchronized (this) {
            if (settled || (writeExpired && Thread.currentThread() == writer)) return false;
            settled = true;
            sub = subscription;
            text = reply.isEmpty() ? null : reply.toString();
            notifyAll();
        }
        // A disconnect can interrupt the MVC task even after its write has thrown.
        // Keep JDBC off that task and retain the writer permit until this one cleanup completes.
        CompletableFuture.runAsync(() -> {
            try {
                if (problem != null && sub != null) sub.cancel();
            } finally {
                save.accept(new Reply(text, problem == null ? sources : List.of()), problem);
            }
        }, Thread::startVirtualThread).join();
        return true;
    }

    // Submission and socket writes can stall even when the model is still producing data.
    private void watch() {
        Thread stalled;
        synchronized (this) {
            while (true) {
                if (closed) return;
                long now = System.nanoTime();
                long left = writeDeadline - now;
                if (!settled) left = Math.min(left, deadline - now);
                if (writeDeadline != 0 && left <= 0) break;
                try {
                    if (writeDeadline == 0) wait();
                    else TimeUnit.NANOSECONDS.timedWait(this, left);
                } catch (InterruptedException stop) {
                    break;
                }
            }
            stalled = writer;
            writeExpired = true;
            if (stalled == null) closed = true;
            else stalled.interrupt();
        }
        try {
            finish(new ConversationException(4005));
        } finally {
            if (stalled == null) release.run();
        }
    }

    private void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            notifyAll();
        }
        release.run();
    }
}
