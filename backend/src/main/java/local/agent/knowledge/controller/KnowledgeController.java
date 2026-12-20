package local.agent.knowledge.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import local.agent.knowledge.api.KnowledgeException;
import local.agent.knowledge.service.ImportService;
import local.agent.knowledge.service.KnowledgeService;
import local.agent.knowledge.service.KnowledgeService.Base;
import local.agent.knowledge.service.KnowledgeService.Document;
import local.agent.knowledge.service.KnowledgeService.PageResult;
import local.agent.knowledge.service.KnowledgeService.Task;
import local.agent.knowledge.service.KnowledgeService.TaskPage;
import local.agent.knowledge.service.KnowledgeSettings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnWebApplication
@RequestMapping("/api/v1/knowledge-bases")
class KnowledgeController {
    private final KnowledgeService service;
    private final ImportService imports;
    private final ObjectReader reader;
    private final KnowledgeSettings settings;

    KnowledgeController(KnowledgeService service, ImportService imports, JsonMapper json, KnowledgeSettings settings) {
        this.service = service;
        this.imports = imports;
        this.settings = settings;
        reader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    record Result<T>(int code, String message, T data) {
        static <T> Result<T> ok(T data) { return new Result<>(200, "成功", data); }
    }

    @GetMapping
    Result<PageResult<Base>> list(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) {
        parameters(request, Set.of("page", "pageSize"));
        return Result.ok(service.list(page, pageSize));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Result<Base> create(HttpServletRequest request) throws IOException {
        var body = read(request, 2);
        return Result.ok(service.create(text(body, "name"), model(body)));
    }

    @PutMapping("/{id}/status")
    Result<Base> status(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request, 2);
        if (!body.path("enabled").isBoolean()) throw new KnowledgeException(7000);
        return Result.ok(service.status(id, version(body), body.get("enabled").booleanValue()));
    }

    @PostMapping("/{id}/rebuild")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Result<Task> rebuild(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = read(request, 2);
        return Result.ok(imports.rebuild(id, version(body), model(body)));
    }

    @GetMapping("/{id}/documents")
    Result<PageResult<Document>> documents(@PathVariable UUID id, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) {
        parameters(request, Set.of("page", "pageSize"));
        return Result.ok(service.documents(id, page, pageSize));
    }

    @PostMapping("/{id}/documents")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Result<Task> upload(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        contentType(request, MediaType.MULTIPART_FORM_DATA_VALUE);
        Part file = null;
        Part version = null;
        try {
            var parts = request.getParts();
            if (parts.size() != 2) throw new KnowledgeException(7000);
            for (var part : parts) {
                if ("file".equals(part.getName())) file = part;
                if ("version".equals(part.getName())) version = part;
            }
        } catch (IllegalStateException tooLarge) {
            throw new KnowledgeException(7002);
        } catch (ServletException | IOException malformed) {
            throw new KnowledgeException(7000);
        }
        if (file == null || version == null || version.getSubmittedFileName() != null) {
            throw new KnowledgeException(7000);
        }
        if (file.getSize() > settings.maxFileBytes()) throw new KnowledgeException(7002);
        String name = file.getSubmittedFileName();
        String disposition = file.getHeader("Content-Disposition");
        if (name == null || disposition == null || disposition.contains("\\")) throw new KnowledgeException(7001);
        try (var field = version.getInputStream(); var input = file.getInputStream()) {
            var value = new String(field.readNBytes(20), StandardCharsets.US_ASCII);
            return Result.ok(imports.upload(id, version(value), name, input));
        }
    }

    @PostMapping("/{id}/documents/{docId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Result<Task> retry(@PathVariable UUID id, @PathVariable UUID docId, HttpServletRequest request) throws IOException {
        return Result.ok(imports.retry(id, docId, version(read(request, 1))));
    }

    @DeleteMapping("/{id}/documents/{docId}")
    Result<Void> remove(@PathVariable UUID id, @PathVariable UUID docId, HttpServletRequest request) {
        parameters(request, Set.of("version"));
        if (request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) {
            throw new KnowledgeException(7000);
        }
        service.remove(id, docId, version(request.getParameter("version")));
        return Result.ok(null);
    }

    @GetMapping("/{id}/tasks")
    Result<TaskPage> tasks(@PathVariable UUID id, @RequestParam(required = false) UUID cursor,
            @RequestParam(defaultValue = "20") int limit, HttpServletRequest request) {
        parameters(request, Set.of("cursor", "limit"));
        return Result.ok(service.tasks(id, cursor, limit));
    }

    private static void parameters(HttpServletRequest request, Set<String> allowed) {
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1 || values[0].isBlank()) throw new KnowledgeException(7000);
        });
    }

    private static void contentType(HttpServletRequest request, String type) {
        if (request.getQueryString() != null || request.getContentType() == null
                || !type.equalsIgnoreCase(request.getContentType().split(";", 2)[0].strip())) {
            throw new KnowledgeException(7000);
        }
    }

    private JsonNode read(HttpServletRequest request, int fields) throws IOException {
        contentType(request, MediaType.APPLICATION_JSON_VALUE);
        byte[] data = request.getInputStream().readNBytes(settings.maxBodyBytes() + 1);
        if (data.length > settings.maxBodyBytes()) throw new KnowledgeException(7002);
        try {
            JsonNode value = reader.readTree(data);
            if (value == null || !value.isObject() || value.size() != fields) throw new KnowledgeException(7000);
            return value;
        } catch (JacksonException e) {
            throw new KnowledgeException(7000);
        }
    }

    private static String text(JsonNode body, String field) {
        if (!body.path(field).isString()) throw new KnowledgeException(7000);
        return body.get(field).stringValue();
    }

    private static UUID model(JsonNode body) {
        String id = text(body, "embeddingModelId");
        try {
            var parsed = UUID.fromString(id);
            if (!parsed.toString().equalsIgnoreCase(id)) throw new KnowledgeException(7000);
            return parsed;
        } catch (IllegalArgumentException e) {
            throw new KnowledgeException(7000);
        }
    }

    private static long version(JsonNode body) {
        var value = body.path("version");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new KnowledgeException(7000);
        }
        return value.longValue();
    }

    private static long version(String value) {
        if (value == null || !value.matches("[0-9]{1,19}")) throw new KnowledgeException(7000);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new KnowledgeException(7000);
        }
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MultipartException.class})
    ResponseEntity<Result<Void>> malformed(Exception e) {
        return error(new KnowledgeException(e instanceof MaxUploadSizeExceededException ? 7002 : 7000));
    }

    @ExceptionHandler(KnowledgeException.class)
    ResponseEntity<Result<Void>> error(KnowledgeException e) {
        return ResponseEntity.status(e.status()).body(new Result<>(e.code(), e.getMessage(), null));
    }
}
