package local.agent.model.service;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import local.agent.model.integration.OpenAiTransport;

/** Cancellation before, during and between attempts, including a race with transport creation. */
class CallControl {
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile OpenAiTransport transport;

    public void cancel() {
        stopped.countDown();
        var client = transport;
        if (client != null) client.cancel();
    }

    final boolean cancelled() {
        return stopped.getCount() == 0;
    }

    final void attach(OpenAiTransport client) {
        transport = client;
        if (cancelled()) {
            client.cancel();
            throw new CancellationException();
        }
    }

    final void delay(Duration time) throws InterruptedException {
        if (stopped.await(time.toNanos(), TimeUnit.NANOSECONDS)) throw new CancellationException();
    }
}
