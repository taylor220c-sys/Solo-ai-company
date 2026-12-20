package local.agent.knowledge.service;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import local.agent.knowledge.api.KnowledgeException;
import local.agent.knowledge.entity.KnowledgeDocument;
import local.agent.knowledge.entity.KnowledgeTask;
import local.agent.knowledge.repository.KnowledgeDocumentRepository;
import local.agent.knowledge.repository.KnowledgeTaskRepository;
import local.agent.knowledge.service.KnowledgeService.Task;
import local.agent.platform.api.FileStorage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication
public class ImportService {
    private final KnowledgeService service;
    private final KnowledgeDocumentRepository documents;
    private final KnowledgeTaskRepository tasks;
    private final EmbeddingService embeddings;
    private final FileStorage files;
    private final KnowledgeSettings settings;
    private final TransactionTemplate transaction;
    private final ImportWorker worker;
    private final ThreadPoolExecutor executor;
    private final Semaphore slots;
    private Thread expirations;

    ImportService(KnowledgeService service, KnowledgeDocumentRepository documents, KnowledgeTaskRepository tasks,
            EmbeddingService embeddings, FileStorage files, KnowledgeSettings settings, TransactionTemplate transaction,
            ImportWorker worker, MeterRegistry metrics) {
        this.service = service;
        this.documents = documents;
        this.tasks = tasks;
        this.embeddings = embeddings;
        this.files = files;
        this.settings = settings;
        this.transaction = transaction;
        this.worker = worker;
        slots = new Semaphore(settings.capacity());
        executor = new ThreadPoolExecutor(settings.workers(), settings.workers(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(settings.capacity()), Thread.ofVirtual().name("knowledge-", 0).factory());
        metrics.gauge("knowledge.imports.active", executor, ThreadPoolExecutor::getActiveCount);
        metrics.gauge("knowledge.imports.queued", executor, pool -> pool.getQueue().size());
    }

    private record Queued(UUID id, long deadline, Runnable action) implements Runnable {
        public void run() { action.run(); }
    }

    @PostConstruct
    void watchQueue() {
        // A rebuild may take hours. Expire waiting imports even when no worker is available.
        expirations = Thread.ofVirtual().name("knowledge-expirations").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(settings.capacityPoll());
                } catch (InterruptedException stopped) {
                    return;
                }
                for (var item : executor.getQueue().toArray()) {
                    if (item instanceof Queued job && job.deadline() - System.nanoTime() <= 0
                            && executor.remove(job)) {
                        try {
                            worker.fail(job.id(), 7012, false, null);
                        } finally {
                            slots.release();
                        }
                    }
                }
            }
        });
    }

    @PreDestroy
    void stop() {
        expirations.interrupt();
        executor.shutdownNow();
    }

    public Task upload(UUID id, long version, String name, InputStream input) {
        DocumentText.validateName(name);
        return submit(id, version, null, null, name, input);
    }

    public Task retry(UUID id, UUID documentId, long version) {
        return submit(id, version, null, documentId, null, null);
    }

    public Task rebuild(UUID id, long version, UUID modelId) {
        return submit(id, version, modelId, null, null, null);
    }

    private record Registration(KnowledgeTask task, UUID fileId) {}

    private Task submit(UUID id, long version, UUID newModel, UUID retry, String name, InputStream input) {
        long deadline = System.nanoTime() + (newModel == null ? settings.importTimeout() : settings.rebuildTimeout())
                .toNanos();
        UUID owner = service.authorize(true);
        if (!slots.tryAcquire()) throw new KnowledgeException(7009);
        boolean accepted = false;
        Registration registration = null;
        try {
            embeddings.check(newModel == null ? service.find(id).embeddingModelId() : newModel);
            registration = transaction.execute(tx -> {
                var base = service.lockForWrite(id, version);
                KnowledgeDocument document = null;
                if (newModel != null) {
                    base.rebuild(newModel);
                } else {
                    if (!base.ready()) throw new KnowledgeException(7007);
                    if (retry != null) {
                        document = service.document(id, retry);
                        if (!document.canRetry()) throw new KnowledgeException(7007);
                        document.retry();
                    } else {
                        document = documents.save(new KnowledgeDocument(id, name));
                    }
                }
                var task = tasks.save(new KnowledgeTask(base, document, owner, settings.splitChars()));
                return new Registration(task, document == null ? null : document.fileId());
            });
            var task = registration.task();
            if (input != null) {
                var source = new LimitedInput(input, settings.maxFileBytes());
                files.writeNew(registration.fileId(), source);
                task = worker.uploaded(task, source.count);
            }
            schedule(task.id(), deadline);
            accepted = true;
            return new Task(task);
        } catch (IOException | RuntimeException failure) {
            var error = switch (failure) {
                case KnowledgeException e -> e;
                case IOException e -> new KnowledgeException(7010);
                case RejectedExecutionException e -> new KnowledgeException(7009);
                default -> new KnowledgeException(1099);
            };
            if (registration != null) worker.fail(registration.task().id(), error.code(), false, null);
            if (error.code() == 1099 && failure instanceof RuntimeException e) throw e;
            throw error;
        } finally {
            if (!accepted) slots.release();
        }
    }

    private void schedule(UUID taskId, long deadline) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                auth.getPrincipal(), null, auth.getAuthorities()));
        executor.execute(new Queued(taskId, deadline, new DelegatingSecurityContextRunnable(() -> {
            try {
                worker.run(taskId, deadline);
            } finally {
                slots.release();
            }
        }, context)));
    }

    static final class LimitedInput extends FilterInputStream {
        private final int limit;
        private long count;

        LimitedInput(InputStream source, int limit) {
            super(source);
            this.limit = limit;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, (int) Math.min(length, limit - count + 1));
            if (n > 0 && (count += n) > limit) throw new KnowledgeException(7002);
            return n;
        }

        @Override
        public int read() throws IOException {
            int n = super.read();
            if (n != -1 && ++count > limit) throw new KnowledgeException(7002);
            return n;
        }
    }
}
