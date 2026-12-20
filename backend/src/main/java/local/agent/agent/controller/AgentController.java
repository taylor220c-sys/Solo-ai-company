package local.agent.agent.controller;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import local.agent.agent.api.AgentException;
import local.agent.agent.api.AgentGateway.Option;
import local.agent.agent.service.AgentService;
import local.agent.agent.service.AgentService.Binding;
import local.agent.agent.service.AgentService.Detail;
import local.agent.agent.service.AgentService.PageResult;
import local.agent.agent.service.AgentService.Summary;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
class AgentController {
    private final AgentService agents;
    private final ObjectReader reader;
    private final int maxBodyBytes;

    AgentController(AgentService agents, JsonMapper json, @Value("${platform.agent.max-body-bytes}") int maxBodyBytes) {
        if (maxBodyBytes < 1 || maxBodyBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid agent request size limit");
        }
        this.agents = agents;
        this.reader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.maxBodyBytes = maxBodyBytes;
    }

    record Result<T>(int code, String message, T data) {
        static <T> Result<T> ok(T data) { return new Result<>(200, "成功", data); }
    }

    @GetMapping("/agents")
    Result<PageResult<Summary>> list(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(agents.list(page, pageSize));
    }

    @GetMapping("/agent-options")
    Result<PageResult<Option>> options(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(agents.options(page, pageSize));
    }

    @GetMapping("/agents/{id}")
    Result<Detail> detail(@PathVariable UUID id) {
        return Result.ok(agents.detail(id));
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    Result<Detail> create(HttpServletRequest request) throws IOException {
        var body = read(request, 3, true);
        return Result.ok(agents.create(text(body, "name"), uuid(body, "modelId"), text(body, "systemPrompt"),
                binding(body)));
    }

    @PutMapping("/agents/{id}")
    Result<Detail> edit(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request, 4, true);
        return Result.ok(agents.edit(id, version(body), text(body, "name"), uuid(body, "modelId"),
                text(body, "systemPrompt"), binding(body)));
    }

    @PutMapping("/agents/{id}/status")
    Result<Summary> status(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request, 2, false);
        if (!body.path("enabled").isBoolean()) throw new AgentException(3000);
        return Result.ok(agents.setEnabled(id, version(body), body.get("enabled").booleanValue()));
    }

    private JsonNode read(HttpServletRequest request, int fields, boolean allowBinding) throws IOException {
        if (request.getQueryString() != null || request.getContentType() == null || !MediaType.APPLICATION_JSON_VALUE
                .equalsIgnoreCase(request.getContentType().split(";", 2)[0].strip())) {
            throw new AgentException(3000);
        }
        if (request.getContentLengthLong() > maxBodyBytes) throw new AgentException(4008);
        byte[] bytes = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (bytes.length > maxBodyBytes) throw new AgentException(4008);
        try {
            JsonNode body = reader.readTree(bytes);
            if (body == null || !body.isObject()) throw new AgentException(3000);
            if (allowBinding && body.has("knowledgeBaseId") && body.has("knowledgeSpaceId")) fields += 2;
            if (body.size() != fields) throw new AgentException(3000);
            return body;
        } catch (JacksonException invalid) {
            throw new AgentException(3000);
        }
    }

    private static String text(JsonNode body, String field) {
        if (!body.path(field).isString()) throw new AgentException(3000);
        return body.get(field).stringValue();
    }

    private static Binding binding(JsonNode body) {
        if (!body.has("knowledgeBaseId")) return null;
        if (body.path("knowledgeBaseId").isNull() && body.path("knowledgeSpaceId").isNull()) {
            return new Binding(null, null);
        }
        return new Binding(uuid(body, "knowledgeBaseId"), uuid(body, "knowledgeSpaceId"));
    }

    private static UUID uuid(JsonNode body, String field) {
        String id = text(body, field);
        try {
            var parsed = UUID.fromString(id);
            if (!parsed.toString().equalsIgnoreCase(id)) throw new AgentException(3000);
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new AgentException(3000);
        }
    }

    private static long version(JsonNode body) {
        var value = body.path("version");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new AgentException(3000);
        }
        return value.longValue();
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Result<Void>> invalidParameter(MethodArgumentTypeMismatchException error) {
        return agentError(new AgentException("id".equals(error.getName()) ? 3000 : 1000));
    }

    @ExceptionHandler(AgentException.class)
    ResponseEntity<Result<Void>> agentError(AgentException error) {
        return ResponseEntity.status(error.status()).body(new Result<>(error.code(), error.getMessage(), null));
    }
}
