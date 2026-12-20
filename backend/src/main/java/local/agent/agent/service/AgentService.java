package local.agent.agent.service;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;

import jakarta.annotation.PostConstruct;
import local.agent.agent.api.AgentException;
import local.agent.agent.api.AgentGateway;
import local.agent.agent.repository.AgentConfigRepository;
import local.agent.agent.repository.AgentRunRepository;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import local.agent.model.api.ModelGateway.ChatLimits;
import local.agent.model.api.ModelGateway.Message;
import local.agent.platform.api.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication
public class AgentService implements AgentGateway {
    private final CurrentUser current;
    private final AgentConfigRepository configs;
    private final AgentRunRepository runs;
    private final ModelGateway models;
    private final TransactionTemplate transaction;
    private final int maxPrompt;

    AgentService(CurrentUser current, AgentConfigRepository configs, AgentRunRepository runs,
            ModelGateway models, TransactionTemplate transaction,
            @Value("${platform.agent.max-prompt-characters}") int maxPrompt) {
        if (maxPrompt < 1) throw new IllegalArgumentException("Invalid agent prompt limit");
        this.current = current;
        this.configs = configs;
        this.runs = runs;
        this.models = models;
        this.transaction = transaction;
        this.maxPrompt = maxPrompt;
    }

    @PostConstruct
    void recover() {
        transaction.executeWithoutResult(tx -> runs.interruptUnfinished(Instant.now()));
    }

    public record PageResult<T>(List<T> list, long total, int page, int pageSize) {}
    public record Summary(UUID id, String name, UUID modelId, boolean enabled, long version,
            long revision, Instant createdAt) {}
    public record Detail(UUID id, String name, UUID modelId, boolean enabled, long version,
            long revision, Instant createdAt, String systemPrompt) {
        Summary summary() { return new Summary(id, name, modelId, enabled, version, revision, createdAt); }
    }

    public PageResult<Summary> list(int page, int pageSize) {
        authorize(true);
        var result = configs.findAllByOrderByCreatedAtDescIdDesc(paging(page, pageSize));
        return new PageResult<>(result.stream().map(a -> new Summary(a.id(), a.name(), a.modelId(),
                a.enabled(), a.version(), a.revision(), a.createdAt())).toList(),
                result.getTotalElements(), page, pageSize);
    }

    public PageResult<Option> options(int page, int pageSize) {
        authorize(false);
        var result = configs.findByEnabledTrueOrderByCreatedAtDescIdDesc(paging(page, pageSize));
        return new PageResult<>(result.stream().map(a -> new Option(a.id(), a.name(), a.revision())).toList(),
                result.getTotalElements(), page, pageSize);
    }

    public Detail detail(UUID id) {
        authorize(true);
        return find(id);
    }

    public Detail create(String name, UUID modelId, String prompt) {
        authorize(true);
        String label = validate(name, prompt);
        checkModel(modelId);
        UUID id = UUID.randomUUID();
        return transaction.execute(tx -> {
            if (configs.create(id, label, modelId, prompt) != 1) throw new AgentException(3002);
            return find(id);
        });
    }

    public Detail edit(UUID id, long version, String name, UUID modelId, String prompt) {
        var before = detail(id);
        if (before.version() != version) throw new AgentException(3003);
        String label = validate(name, prompt);
        checkModel(modelId);
        boolean changed = !before.modelId().equals(modelId) || !before.systemPrompt().equals(prompt);
        if (!changed && before.name().equals(label)) return before;
        long revision = changed ? before.revision() + 1 : before.revision();
        try {
            return transaction.execute(tx -> {
                if (configs.edit(id, version, label, modelId, prompt, revision) != 1) throw new AgentException(3003);
                return find(id);
            });
        } catch (DataIntegrityViolationException error) {
            if (error.getMostSpecificCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                throw new AgentException(3002);
            }
            throw error;
        }
    }

    public Summary setEnabled(UUID id, long version, boolean enabled) {
        var before = detail(id);
        if (before.version() != version) throw new AgentException(3003);
        if (before.enabled() == enabled) return before.summary();
        if (enabled) checkModel(before.modelId());
        return transaction.execute(tx -> {
            if (configs.setEnabled(id, version, enabled) != 1) throw new AgentException(3003);
            return find(id).summary();
        });
    }

    @Override
    public Option check(UUID agentId, long revision) {
        authorize(false);
        var agent = active(agentId, revision);
        checkModel(agent.modelId());
        return new Option(agent.id(), agent.name(), agent.revision());
    }

    @Override
    public Flow.Publisher<Chunk> stream(UUID turnId, UUID agentId, long revision, List<Pair> history,
            String text, Duration remaining) {
        long deadline = System.nanoTime() + remaining.toNanos();
        UUID owner = authorize(false);
        var agent = active(agentId, revision);
        var input = messages(agent.systemPrompt(), history, text, checkModel(agent.modelId()));
        try {
            var source = models.stream(agent.modelId(), input, Duration.ofNanos(deadline - System.nanoTime()));
            return new AgentStream(turnId, owner, agent, source, runs, transaction, deadline);
        } catch (ModelException error) {
            throw translate(error);
        }
    }

    // Fetch newest first, stop at the first pair that does not fit, then send oldest first.
    static List<Message> messages(String prompt, List<Pair> history, String text, ChatLimits limits) {
        long length = (long) prompt.length() + text.length();
        if (limits.maxItems() < 2 || length > limits.maxCharacters()) throw new AgentException(3010);
        int pairs = 0;
        for (Pair pair : history) {
            length += (long) pair.userText().length() + pair.assistantText().length();
            if (length > limits.maxCharacters() || pairs >= (limits.maxItems() - 2) / 2) break;
            pairs++;
        }
        var result = new ArrayList<Message>(2 + pairs * 2);
        result.add(new Message("system", prompt));
        for (int i = pairs - 1; i >= 0; i--) {
            result.add(new Message("user", history.get(i).userText()));
            result.add(new Message("assistant", history.get(i).assistantText()));
        }
        result.add(new Message("user", text));
        return result;
    }

    private Detail find(UUID id) {
        var a = configs.findById(id).orElseThrow(() -> new AgentException(3001));
        return new Detail(a.id(), a.name(), a.modelId(), a.enabled(), a.version(),
                a.revision(), a.createdAt(), a.systemPrompt());
    }

    private Detail active(UUID id, long revision) {
        var agent = find(id);
        if (!agent.enabled()) throw new AgentException(3004);
        if (agent.revision() != revision) throw new AgentException(3005);
        return agent;
    }

    private ChatLimits checkModel(UUID modelId) {
        try {
            return models.checkChatModel(modelId);
        } catch (ModelException error) {
            throw translate(error);
        }
    }

    static AgentException translate(Throwable error) {
        if (!(error instanceof ModelException model)) return new AgentException(1099);
        return new AgentException(switch (model.code()) {
            case 1000, 1002, 1004, 1005 -> model.code();
            case 2000, 2001, 2003, 2004 -> 3004;
            case 2005 -> 4004;
            case 2006, 2007, 2008, 2009, 2010, 2011 -> model.code() + 1000;
            case 2012 -> 4005;
            case 2013 -> 3012;
            default -> 1099;
        });
    }

    private UUID authorize(boolean admin) {
        var user = current.current();
        if (user.mustChangePassword()) throw new AgentException(1005);
        if (admin && !"ADMIN".equals(user.role())) throw new AgentException(1004);
        return user.id();
    }

    private String validate(String name, String prompt) {
        String label = name.strip();
        if (label.isEmpty() || label.codePointCount(0, label.length()) > 64
                || name.chars().anyMatch(Character::isISOControl)
                || prompt.isBlank() || prompt.length() > maxPrompt
                || validLength(name) != name.length() || validLength(prompt) != prompt.length()) {
            throw new AgentException(3000);
        }
        return label;
    }

    // Reject unpaired surrogates and NUL before passing any text to PostgreSQL.
    static int validLength(String value) {
        int i = 0;
        while (i < value.length()) {
            int cp = value.codePointAt(i);
            if (cp == 0 || Character.getType(cp) == Character.SURROGATE) break;
            i += Character.charCount(cp);
        }
        return i;
    }

    private static PageRequest paging(int page, int size) {
        if (page < 1 || size < 1 || size > 100 || (long) (page - 1) * size > Integer.MAX_VALUE) {
            throw new AgentException(1000);
        }
        return PageRequest.of(page - 1, size);
    }
}
