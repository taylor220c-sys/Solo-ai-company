package local.agent.model.controller;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import local.agent.model.api.ModelException;
import local.agent.model.service.ModelCallService;
import local.agent.model.service.ModelCallService.TestResult;
import local.agent.model.service.ModelConfigService;
import local.agent.model.service.ModelConfigService.Model;
import local.agent.model.service.ModelConfigService.PageResult;
import local.agent.model.service.ModelConfigService.Provider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnWebApplication
@RequestMapping("/api/v1")
class ModelController {
    private final ModelConfigService config;
    private final ModelCallService calls;
    private final ObjectReader reader;
    private final int maxBodyBytes;

    ModelController(ModelConfigService config, ModelCallService calls, JsonMapper json,
            @Value("${platform.model.max-body-bytes}") int maxBodyBytes) {
        if (maxBodyBytes < 1 || maxBodyBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid model request size limit");
        }
        this.config = config;
        this.calls = calls;
        this.reader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.maxBodyBytes = maxBodyBytes;
    }

    record Result<T>(int code, String message, T data) {
        static <T> Result<T> ok(T data) {
            return new Result<>(200, "成功", data);
        }
    }

    @GetMapping("/model-providers")
    Result<PageResult<Provider>> providers(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(config.listProviders(page, pageSize));
    }

    @PostMapping("/model-providers")
    @ResponseStatus(HttpStatus.CREATED)
    Result<Provider> createProvider(HttpServletRequest request) throws IOException {
        var body = read(request);
        String auth = text(body, "authType");
        boolean bearer = "BEARER".equals(auth);
        requireSize(body, bearer ? 4 : 3);
        return Result.ok(config.createProvider(text(body, "name"), text(body, "baseUrl"), auth,
                bearer ? text(body, "apiKey") : null));
    }

    @PutMapping("/model-providers/{id}/credential")
    Result<Provider> credential(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request);
        requireSize(body, 2);
        return Result.ok(config.replaceCredential(id, version(body, "version"), text(body, "apiKey")));
    }

    @PutMapping("/model-providers/{id}/status")
    Result<Provider> providerStatus(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request);
        return Result.ok(config.setProviderEnabled(id, version(body, "version"), enabled(body)));
    }

    @GetMapping("/models")
    Result<PageResult<Model>> models(@RequestParam UUID providerId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(config.listModels(providerId, page, pageSize));
    }

    @PostMapping("/models")
    @ResponseStatus(HttpStatus.CREATED)
    Result<Model> createModel(HttpServletRequest request) throws IOException {
        var body = read(request);
        requireSize(body, 3);
        UUID providerId;
        try {
            providerId = UUID.fromString(text(body, "providerId"));
        } catch (IllegalArgumentException error) {
            throw new ModelException(2000);
        }
        return Result.ok(config.createModel(providerId, text(body, "remoteModel"), text(body, "kind")));
    }

    @PutMapping("/models/{id}/status")
    Result<Model> modelStatus(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request);
        return Result.ok(config.setModelEnabled(id, version(body, "version"), enabled(body)));
    }

    @PostMapping("/models/{id}/test-connection")
    Result<TestResult> test(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request);
        requireSize(body, 2);
        return Result.ok(calls.test(id, version(body, "version"), version(body, "providerVersion")));
    }

    private JsonNode read(HttpServletRequest request) throws IOException {
        if (request.getQueryString() != null || request.getContentLengthLong() > maxBodyBytes
                || request.getContentType() == null || !MediaType.APPLICATION_JSON_VALUE
                        .equalsIgnoreCase(request.getContentType().split(";", 2)[0].strip())) {
            throw new ModelException(2000);
        }
        // Also enforce the limit for chunked requests before handing any data to Jackson.
        byte[] bytes = request.getInputStream().readNBytes(maxBodyBytes + 1);
        try {
            if (bytes.length > maxBodyBytes) {
                throw new ModelException(2000);
            }
            JsonNode body = reader.readTree(bytes);
            if (body == null || !body.isObject()) {
                throw new ModelException(2000);
            }
            return body;
        } catch (JacksonException invalid) {
            throw new ModelException(2000);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static void requireSize(JsonNode body, int count) {
        if (body.size() != count) {
            throw new ModelException(2000);
        }
    }

    private static String text(JsonNode body, String field) {
        if (!body.path(field).isString()) {
            throw new ModelException(2000);
        }
        return body.get(field).stringValue();
    }

    private static long version(JsonNode body, String field) {
        var value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new ModelException(2000);
        }
        return value.longValue();
    }

    private static boolean enabled(JsonNode body) {
        requireSize(body, 2);
        if (!body.path("enabled").isBoolean()) {
            throw new ModelException(2000);
        }
        return body.get("enabled").booleanValue();
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Result<Void>> invalidParameter(Exception error) {
        boolean paging = error instanceof MethodArgumentTypeMismatchException mismatch
                && ("page".equals(mismatch.getName()) || "pageSize".equals(mismatch.getName()));
        return modelError(new ModelException(paging ? 1000 : 2000));
    }

    @ExceptionHandler(ModelException.class)
    ResponseEntity<Result<Void>> modelError(ModelException error) {
        return ResponseEntity.status(error.status()).body(new Result<>(error.code(), error.getMessage(), null));
    }
}
