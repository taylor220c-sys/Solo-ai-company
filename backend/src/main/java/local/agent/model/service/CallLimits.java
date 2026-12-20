package local.agent.model.service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import local.agent.model.api.ModelException;

/** Check all three limits together. Retain counters only while a transport is active. */
final class CallLimits {
    private final CallSettings settings;
    private final Map<UUID, Integer> providers = new HashMap<>();
    private final Map<UUID, Integer> users = new HashMap<>();
    private int active;

    CallLimits(CallSettings settings) {
        this.settings = settings;
    }

    synchronized boolean available(UUID provider, UUID user) {
        return active < settings.global() && providers.getOrDefault(provider, 0) < settings.perProvider()
                && users.getOrDefault(user, 0) < settings.perUser();
    }

    synchronized void acquire(UUID provider, UUID user) {
        if (!available(provider, user)) throw new ModelException(2005);
        active++;
        providers.merge(provider, 1, Integer::sum);
        users.merge(user, 1, Integer::sum);
    }

    synchronized void release(UUID provider, UUID user) {
        active--;
        providers.compute(provider, (id, n) -> n == 1 ? null : n - 1);
        users.compute(user, (id, n) -> n == 1 ? null : n - 1);
    }

    synchronized int active() {
        return active;
    }
}
