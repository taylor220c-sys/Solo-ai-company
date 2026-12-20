package local.agent.conversation.service;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import local.agent.agent.api.AgentException;
import local.agent.agent.api.AgentGateway;
import local.agent.conversation.entity.ConversationSession;
import local.agent.conversation.entity.ConversationTurn;
import local.agent.conversation.repository.ConversationRepository;
import local.agent.conversation.repository.TurnRepository;
import local.agent.platform.api.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@ConditionalOnWebApplication
public class ConversationService {
    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    private final ConversationRepository sessions;
    private final TurnRepository turns;
    private final AgentGateway agents;
    private final CurrentUser current;
    private final ConversationSettings settings;
    private final TransactionTemplate transaction;
    private final JsonMapper json;
    private final Map<UUID, Integer> users = new HashMap<>();
    private int active;

    ConversationService(ConversationRepository sessions, TurnRepository turns, AgentGateway agents,
            CurrentUser current, ConversationSettings settings, TransactionTemplate transaction, MeterRegistry metrics,
            JsonMapper json) {
        this.sessions = sessions;
        this.turns = turns;
        this.agents = agents;
        this.current = current;
        this.settings = settings;
        this.transaction = transaction;
        this.json = json;
        metrics.gauge("conversation.writers.active", this, ConversationService::active);
    }

    @PostConstruct
    void recover() {
        transaction.executeWithoutResult(tx -> turns.interruptUnfinished(Instant.now()));
    }

    public record Summary(UUID id, UUID agentId, String agentName, long revision, Instant createdAt) {
        static Summary of(ConversationSession s) {
            return new Summary(s.id(), s.agentId(), s.agentName(), s.revision(), s.createdAt());
        }
    }

    public record Source(int number, String documentName, int chunkNo) {}
    public record Turn(UUID turnId, long turnNo, UUID clientRequestId, String userText, String assistantText,
            String status, Integer errorCode, boolean remoteUnknown, Instant createdAt, Instant finishedAt,
            List<Source> sources) {}

    private Turn detail(ConversationTurn t) {
        return new Turn(t.id(), t.turnNo(), t.clientRequestId(), t.userText(), t.assistantText(),
                t.status(), t.errorCode(), t.remoteUnknown(), t.createdAt(), t.finishedAt(),
                List.of(json.readValue(t.sources(), Source[].class)));
    }

    public record Page<T>(List<T> list, UUID nextCursor, boolean hasMore) {}

    public Summary create(UUID agentId, long revision) {
        var user = user();
        AgentGateway.Option option;
        try {
            option = agents.check(agentId, revision);
        } catch (AgentException failure) {
            throw ConversationException.from(failure);
        }
        UUID id = UUID.randomUUID();
        return transaction.execute(tx -> {
            sessions.create(id, user, option.id(), option.revision(), option.name());
            return Summary.of(owned(id, user));
        });
    }

    public Page<Summary> sessions(UUID cursor, int limit) {
        UUID user = user();
        var page = page(limit);
        List<ConversationSession> rows;
        if (cursor == null) {
            rows = sessions.findByOwnerIdOrderByCreatedAtDescIdDesc(user, page);
        } else {
            var last = sessions.findByIdAndOwnerId(cursor, user).orElseThrow(ConversationException::invalid);
            rows = sessions.before(user, last.createdAt(), cursor, page);
        }
        boolean more = rows.size() > limit;
        return new Page<>(rows.stream().limit(limit).map(Summary::of).toList(),
                more ? rows.get(limit - 1).id() : null, more);
    }

    public Page<Turn> turns(UUID id, UUID cursor, int limit) {
        owned(id, user());
        long before = cursor == null ? Long.MAX_VALUE
                : turns.cursor(id, cursor).orElseThrow(ConversationException::invalid);
        var rows = turns.findByConversationIdAndTurnNoLessThanOrderByTurnNoDesc(id, before, page(limit));
        boolean more = rows.size() > limit;
        return new Page<>(rows.stream().limit(limit).map(this::detail).toList(),
                more ? rows.get(limit - 1).id() : null, more);
    }

    public Turn turn(UUID id, UUID requestId) {
        owned(id, user());
        return turns.findByConversationIdAndClientRequestId(id, requestId)
                .map(this::detail).orElseThrow(() -> new ConversationException(4001));
    }

    public TurnStream send(UUID id, UUID requestId, String text) {
        long started = System.nanoTime();
        UUID user = user();
        var session = owned(id, user);
        if (text.isBlank() || text.length() > settings.maxTextCharacters()
                || text.codePoints().anyMatch(c -> c == 0 || c >= 0xd800 && c <= 0xdfff)) {
            throw ConversationException.invalid();
        }
        checkAvailable(id, requestId);
        try {
            agents.check(session.agentId(), session.revision());
        } catch (AgentException failure) {
            throw ConversationException.from(failure);
        }

        UUID turnId = UUID.randomUUID();
        acquire(user);
        boolean registered = false;
        try {
            long number = transaction.execute(tx -> {
                var locked = sessions.findLockedByIdAndOwnerId(id, user)
                        .orElseThrow(() -> new ConversationException(4001));
                checkAvailable(id, requestId);
                long next = Math.incrementExact(locked.lastTurnNo());
                if (sessions.advance(id, user, next) != 1) throw new ConversationException(4001);
                turns.start(turnId, id, next, requestId, text);
                return next;
            });
            registered = true;
            var history = settings.historyTurns() == 0 ? List.<AgentGateway.Pair>of()
                    : turns.history(id, number, PageRequest.of(0, settings.historyTurns())).stream()
                        .map(row -> new AgentGateway.Pair(row.getUserText(), row.getAssistantText())).toList();
            long remaining = settings.total().toNanos() - (System.nanoTime() - started);
            if (remaining <= 0) throw new ConversationException(4005);
            var source = agents.stream(turnId, session.agentId(), session.revision(), history, text,
                    Duration.ofNanos(remaining));
            return new TurnStream(new TurnStream.Start(turnId, number, requestId), settings, started, source,
                    (reply, failure) -> finish(id, turnId, started, reply, failure), () -> release(user)).monitor();
        } catch (RuntimeException error) {
            var problem = ConversationException.from(error);
            try {
                if (registered) finish(id, turnId, started, new TurnStream.Reply(null, List.of()), problem);
            } finally {
                release(user);
            }
            throw problem;
        }
    }

    private void finish(UUID session, UUID id, long start, TurnStream.Reply reply, ConversationException failure) {
        long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
        String sources = json.writeValueAsString(reply.sources());
        boolean interrupted = Thread.interrupted();
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    int count = transaction.execute(tx -> turns.finish(session, id, reply.text(),
                            failure == null ? "SUCCEEDED" : failure.outcome(),
                            failure == null ? null : failure.code(), failure != null && failure.remoteUnknown(),
                            Instant.now(), millis, sources));
                    if (count == 1) return;
                    throw new IllegalStateException("Could not confirm turn status");
                } catch (RuntimeException error) {
                    log.error("Could not save turn {} (attempt {}, {})", id, attempt, error.getClass().getSimpleName());
                    if (attempt >= 2 || System.nanoTime() - start >= settings.total().toNanos()) throw error;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void checkAvailable(UUID session, UUID requestId) {
        if (turns.existsByConversationIdAndClientRequestId(session, requestId)) throw new ConversationException(4002);
        if (turns.running(session) != 0) throw new ConversationException(4003);
    }

    private UUID user() {
        var identity = current.current();
        if (identity.mustChangePassword()) throw new ConversationException(1005);
        return identity.id();
    }

    private ConversationSession owned(UUID session, UUID owner) {
        return sessions.findByIdAndOwnerId(session, owner).orElseThrow(() -> new ConversationException(4001));
    }

    private PageRequest page(int limit) {
        if (limit < 1 || limit > 100) throw ConversationException.invalid();
        return PageRequest.of(0, limit + 1);
    }

    private synchronized void acquire(UUID owner) {
        if (active >= settings.global() || users.getOrDefault(owner, 0) >= settings.perUser()) {
            throw new ConversationException(4004);
        }
        users.merge(owner, 1, Integer::sum);
        active++;
    }

    private synchronized void release(UUID owner) {
        users.compute(owner, (id, n) -> n == 1 ? null : n - 1);
        active--;
    }

    synchronized int active() { return active; }
}
