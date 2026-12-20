package local.agent.knowledge.repository;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.stereotype.Repository;

@Repository
public class QueryCancellation {
    private final EntityManager entityManager;

    QueryCancellation(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    // Capture the actual transaction-bound session here, never resolve a proxy on the cancelling thread.
    public Runnable current() {
        return entityManager.unwrap(Session.class)::cancelQuery;
    }
}
