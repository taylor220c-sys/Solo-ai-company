package local.agent.conversation.controller;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import local.agent.conversation.service.ConversationException;
import local.agent.conversation.service.ConversationService;
import local.agent.conversation.service.ConversationService.Page;
import local.agent.conversation.service.ConversationService.Summary;
import local.agent.conversation.service.ConversationService.Turn;
import local.agent.conversation.service.ConversationSettings;
import local.agent.conversation.service.TurnStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;

@RestController
@ConditionalOnWebApplication
@RequestMapping("/api/v1/conversations")
class ConversationController {
    private final ConversationService service;
    private final JsonMapper json;
    private final ObjectReader reader;
    private final int maxBytes;

    ConversationController(ConversationService service, ConversationSettings settings, JsonMapper json) {
        this.service = service;
        this.json = json;
        this.maxBytes = settings.maxBodyBytes();
        reader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    record Result<T>(int code, String message, T data) {
        static <T> Result<T> ok(T data) {
            return new Result<>(200, "成功", data);
        }
    }

    @GetMapping
    Result<Page<Summary>> list(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(service.sessions(cursor == null ? null : uuid(cursor), limit));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Result<Summary> create(HttpServletRequest request) throws IOException {
        JsonNode body = read(request);
        var revision = body.path("revision");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 0) {
            throw ConversationException.invalid();
        }
        return Result.ok(service.create(uuid(body.path("agentId").stringValue(null)), revision.longValue()));
    }

    @GetMapping("/{id}/turns")
    Result<Page<Turn>> turns(@PathVariable UUID id, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(service.turns(id, cursor == null ? null : uuid(cursor), limit));
    }

    @GetMapping("/{id}/turns/{requestId}")
    Result<Turn> turn(@PathVariable UUID id, @PathVariable UUID requestId) {
        return Result.ok(service.turn(id, requestId));
    }

    @PostMapping("/{id}/turns")
    StreamingResponseBody send(@PathVariable UUID id, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        var body = read(request);
        if (!body.path("text").isString()) throw ConversationException.invalid();
        var stream = service.send(id, uuid(body.path("clientRequestId").stringValue(null)),
                body.get("text").stringValue());
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return output -> stream.writeTo(new TurnStream.Output() {
            @Override
            public void event(String name, Object data) throws IOException {
                sendFrame("event: " + name + "\ndata: " + json.writeValueAsString(data) + "\n\n");
            }

            @Override
            public void heartbeat() throws IOException {
                sendFrame(": ping\n\n");
            }

            private void sendFrame(String frame) throws IOException {
                output.write(frame.getBytes(UTF_8));
                output.flush();
                response.flushBuffer();
            }
        });
    }

    private JsonNode read(HttpServletRequest request) throws IOException {
        if (request.getQueryString() != null || request.getContentType() == null
                || !MediaType.APPLICATION_JSON_VALUE.equalsIgnoreCase(request.getContentType().split(";", 2)[0].strip())) {
            throw ConversationException.invalid();
        }
        if (request.getContentLengthLong() > maxBytes) throw ConversationException.tooLarge();
        byte[] bytes = request.getInputStream().readNBytes(maxBytes + 1);
        try {
            if (bytes.length > maxBytes) throw ConversationException.tooLarge();
            JsonNode body = reader.readTree(bytes);
            if (body == null || !body.isObject() || body.size() != 2) throw ConversationException.invalid();
            return body;
        } catch (JacksonException invalid) {
            throw ConversationException.invalid();
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private UUID uuid(String value) {
        try {
            if (value == null) throw ConversationException.invalid();
            var id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw ConversationException.invalid();
            return id;
        } catch (IllegalArgumentException invalid) {
            throw ConversationException.invalid();
        }
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Result<Void>> invalidParameter() {
        return error(ConversationException.invalid());
    }

    @ExceptionHandler(ConversationException.class)
    ResponseEntity<Result<Void>> error(ConversationException error) {
        return ResponseEntity.status(error.status()).body(new Result<>(error.code(), error.getMessage(), null));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void disconnected() {
        // MVC may flush once more after the client has already closed the stream.
    }
}
