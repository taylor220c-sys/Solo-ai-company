package local.agent.model.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import local.agent.model.api.ModelException;
import local.agent.model.entity.ModelConfig;
import local.agent.model.repository.ModelConfigRepository;
import local.agent.model.repository.ModelProviderRepository;
import local.agent.model.repository.ModelProviderRepository.Summary;
import local.agent.platform.api.CurrentUser;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ModelConfigService {
    private final CurrentUser currentUser;
    private final ModelProviderRepository providers;
    private final ModelConfigRepository models;
    private final ModelAddressPolicy addresses;
    private final CredentialService credentials;
    private final TransactionTemplate transaction;

    ModelConfigService(CurrentUser currentUser, ModelProviderRepository providers,
            ModelConfigRepository models, ModelAddressPolicy addresses,
            CredentialService credentials, TransactionTemplate transaction) {
        this.currentUser = currentUser;
        this.providers = providers;
        this.models = models;
        this.addresses = addresses;
        this.credentials = credentials;
        this.transaction = transaction;
    }

    public record PageResult<T>(List<T> list, long total, int page, int pageSize) {}

    public record Provider(UUID id, String name, String baseUrl, String authType, boolean hasCredential,
            boolean enabled, long version, Instant createdAt) {
        static Provider from(Summary p) {
            return new Provider(p.getId(), p.getName(), p.getBaseUrl(), p.getAuthType(),
                    "BEARER".equals(p.getAuthType()), p.getEnabled(), p.getVersion(), p.getCreatedAt());
        }
    }

    public record Model(UUID id, UUID providerId, String remoteModel, String kind, boolean enabled,
            long version, Instant createdAt) {
        static Model from(ModelConfig m) {
            return new Model(m.id(), m.providerId(), m.remoteModel(), m.kind(), m.enabled(),
                    m.version(), m.createdAt());
        }
    }

    // Used only by the call service, never returned by a controller or stored in a call record.
    public record Target(UUID providerId, long providerVersion, long version, String baseUrl, String apiKey,
            String remoteModel, String kind) {
        @Override
        public String toString() {
            return "Target[providerId=" + providerId + ", version=" + version + "]";
        }
    }

    public PageResult<Provider> listProviders(int page, int pageSize) {
        requireAdmin();
        var result = providers.findAllByOrderByCreatedAtDescIdDesc(paging(page, pageSize));
        return new PageResult<>(result.stream().map(Provider::from).toList(), result.getTotalElements(),
                page, pageSize);
    }

    public Provider createProvider(String name, String baseUrl, String authType, String apiKey) {
        requireAdmin();
        addresses.validate(baseUrl, authType);
        String label = name.strip();
        if (label.isEmpty() || label.codePointCount(0, label.length()) > 64
                || name.chars().anyMatch(Character::isISOControl) || ("NONE".equals(authType) && apiKey != null)) {
            throw new ModelException(2000);
        }
        UUID id = UUID.randomUUID();
        var sealed = "NONE".equals(authType) ? null : credentials.seal(id, baseUrl, apiKey,
                providers.findFirstByAuthTypeOrderByCreatedAtAscIdAsc("BEARER").orElse(null));
        return transaction.execute(status -> {
            int inserted = providers.insertProvider(id, label, baseUrl, authType,
                    sealed == null ? null : sealed.format(), sealed == null ? null : sealed.nonce(),
                    sealed == null ? null : sealed.ciphertext());
            if (inserted != 1) {
                throw new ModelException(2002);
            }
            return Provider.from(summary(id));
        });
    }

    public Provider replaceCredential(UUID id, long version, String apiKey) {
        requireAdmin();
        var provider = providers.findById(id).orElseThrow(() -> new ModelException(2001));
        checkVersion(provider.version(), version);
        if (!"BEARER".equals(provider.authType())) {
            throw new ModelException(2000);
        }
        addresses.validate(provider.baseUrl(), provider.authType());
        var sealed = credentials.seal(id, provider.baseUrl(), apiKey, provider);
        return transaction.execute(status -> {
            changed(providers.replaceCredential(id, version, sealed.nonce(), sealed.ciphertext()));
            return Provider.from(summary(id));
        });
    }

    public Provider setProviderEnabled(UUID id, long version, boolean enabled) {
        requireAdmin();
        return transaction.execute(status -> {
            var p = summary(id);
            checkVersion(p.getVersion(), version);
            if (p.getEnabled() == enabled) {
                return Provider.from(p);
            }
            changed(providers.updateStatus(id, version, enabled));
            return Provider.from(summary(id));
        });
    }

    public PageResult<Model> listModels(UUID providerId, int page, int pageSize) {
        requireAdmin();
        var pageable = paging(page, pageSize);
        summary(providerId);
        var result = models.findByProviderIdOrderByCreatedAtDescIdDesc(providerId, pageable);
        return new PageResult<>(result.stream().map(Model::from).toList(), result.getTotalElements(),
                page, pageSize);
    }

    public Model createModel(UUID providerId, String remoteModel, String kind) {
        requireAdmin();
        if (!("CHAT".equals(kind) || "EMBEDDING".equals(kind)) || remoteModel.isBlank()
                || !remoteModel.equals(remoteModel.strip()) || remoteModel.chars().anyMatch(Character::isISOControl)
                || remoteModel.codePointCount(0, remoteModel.length()) > 256) {
            throw new ModelException(2000);
        }
        UUID id = UUID.randomUUID();
        return transaction.execute(status -> {
            summary(providerId);
            if (models.insertModel(id, providerId, remoteModel, kind) != 1) {
                throw new ModelException(2002);
            }
            return Model.from(model(id));
        });
    }

    public Model setModelEnabled(UUID id, long version, boolean enabled) {
        requireAdmin();
        return transaction.execute(status -> {
            var m = model(id);
            checkVersion(m.version(), version);
            if (m.enabled() == enabled) {
                return Model.from(m);
            }
            changed(models.updateStatus(id, version, enabled));
            return Model.from(model(id));
        });
    }

    public Target resolve(UUID modelId) {
        var selection = models.findSelection(modelId).orElseThrow(() -> new ModelException(2001));
        var m = selection.getConfig();
        var p = selection.getProvider();
        if (!p.enabled() || !m.enabled()) {
            throw new ModelException(2004);
        }
        addresses.validate(p.baseUrl(), p.authType());
        String key = "NONE".equals(p.authType()) ? null
                : credentials.open(p.id(), p.baseUrl(), CredentialService.credential(p));
        return new Target(p.id(), p.version(), m.version(), p.baseUrl(), key, m.remoteModel(), m.kind());
    }

    private void requireAdmin() {
        var user = currentUser.current();
        if (user.mustChangePassword()) {
            throw new ModelException(1005);
        }
        if (!"ADMIN".equals(user.role())) {
            throw new ModelException(1004);
        }
    }

    private Summary summary(UUID id) {
        return providers.findSummaryById(id).orElseThrow(() -> new ModelException(2001));
    }

    private ModelConfig model(UUID id) {
        return models.findById(id).orElseThrow(() -> new ModelException(2001));
    }

    private static PageRequest paging(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || (long) (page - 1) * pageSize > Integer.MAX_VALUE) {
            throw new ModelException(1000);
        }
        return PageRequest.of(page - 1, pageSize);
    }

    private static void checkVersion(long actual, long expected) {
        if (actual != expected) {
            throw new ModelException(2003);
        }
    }

    private static void changed(int rows) {
        if (rows != 1) {
            throw new ModelException(2003);
        }
    }
}
