package local.agent.knowledge.service;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import local.agent.knowledge.api.KnowledgeException;
import local.agent.model.api.ModelException;
import local.agent.model.api.ModelGateway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication
class EmbeddingService {
    final ModelGateway models;

    EmbeddingService(ModelGateway models) {
        this.models = models;
    }

    ModelGateway.EmbeddingLimits check(UUID id) {
        try {
            return models.checkEmbeddingModel(id);
        } catch (ModelException e) {
            throw translate(e);
        }
    }

    static KnowledgeException translate(ModelException e) {
        return switch (e.code()) {
            case 2000, 2001, 2003, 2004 -> new KnowledgeException(7007);
            default -> new KnowledgeException(e.code(), e.getMessage(), e.status());
        };
    }

    static int dimension(List<float[]> vectors, int count) {
        if (vectors.size() != count || count < 1) throw new KnowledgeException(7011);
        int dimension = vectors.getFirst().length;
        if (dimension < 1 || dimension > 16000) throw new KnowledgeException(7011);
        for (float[] vector : vectors) {
            if (vector.length != dimension) throw new KnowledgeException(7011);
            double norm = 0;
            for (float v : vector) norm += (double) v * v;
            if (!(norm > 0) || !Double.isFinite(norm)) throw new KnowledgeException(7011);
        }
        return dimension;
    }

    static String parameter(float[] vector) {
        return Arrays.toString(vector);
    }
}
