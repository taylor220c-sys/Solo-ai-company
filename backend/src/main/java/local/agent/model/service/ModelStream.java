package local.agent.model.service;

import java.util.concurrent.CancellationException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway.Chunk;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;

/** Single subscription. Deliver directly to the reader without a queue of pending chunks. */
final class ModelStream extends CallControl implements Flow.Publisher<Chunk>, Flow.Subscription {
    private final long deadline;
    private final Semaphore slots;
    private final Thread worker;
    private Flow.Subscriber<? super Chunk> reader;
    private long demand;
    private boolean started;

    ModelStream(long deadline, Semaphore slots, Consumer<ModelStream> invocation) {
        this.deadline = deadline;
        this.slots = slots;
        worker = Thread.ofVirtual().unstarted(new DelegatingSecurityContextRunnable(() -> {
            try {
                if (!cancelled()) invocation.accept(this);
                if (!cancelled()) reader.onComplete();
            } catch (RuntimeException error) {
                if (!cancelled()) reader.onError(error);
            } finally {
                slots.release();
            }
        }));
    }

    @Override
    public synchronized void subscribe(Flow.Subscriber<? super Chunk> subscriber) {
        if (reader != null) {
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long n) {}
                public void cancel() {}
            });
            subscriber.onError(new IllegalStateException("This stream already has a reader"));
            return;
        }
        reader = java.util.Objects.requireNonNull(subscriber);
        reader.onSubscribe(this);
    }

    @Override
    public synchronized void request(long n) {
        if (cancelled()) return;
        if (n <= 0) {
            cancel();
            reader.onError(new IllegalArgumentException("Positive demand required"));
            return;
        }
        demand = n >= Long.MAX_VALUE - demand ? Long.MAX_VALUE : demand + n;
        notifyAll();
        if (!started) {
            started = true;
            if (slots.tryAcquire()) {
                worker.start();
            } else {
                super.cancel();
                reader.onError(new ModelException(2005));
            }
        }
    }

    @Override
    public void cancel() {
        super.cancel();
        synchronized (this) { notifyAll(); }
        worker.interrupt();
    }

    void send(Chunk item) {
        synchronized (this) {
            while (!cancelled() && demand == 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0) throw new ModelException(2012);
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                }
            }
            if (cancelled()) throw new CancellationException();
            if (demand != Long.MAX_VALUE) demand--;
        }
        reader.onNext(item);
    }
}
