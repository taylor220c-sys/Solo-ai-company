package local.agent.model.integration;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.LogLevel;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIServiceException;
import local.agent.model.api.ModelGateway;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.ForwardingSource;
import okio.Okio;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** One outbound attempt, including a stream until the underlying exchange has ended. */
public final class OpenAiTransport implements AutoCloseable {
    public record Output(String text, List<float[]> vectors, Long inputTokens, Long outputTokens) {}

    public static final class Failure extends RuntimeException {
        private final int code;
        private final boolean retryable;
        private final Duration retryAfter;
        private final boolean remoteUnknown;

        private Failure(int code, boolean retryable, Duration retryAfter, boolean remoteUnknown) {
            super("Model request failed (" + code + ")");
            this.code = code;
            this.retryable = retryable;
            this.retryAfter = retryAfter;
            this.remoteUnknown = remoteUnknown;
        }

        public int code() { return code; }
        public boolean retryable() { return retryable; }
        public Duration retryAfter() { return retryAfter; }
        public boolean remoteUnknown() { return remoteUnknown; }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final OkHttpClient http;
    private final OpenAIClient sdk;
    private final String remoteModel;
    private final CountDownLatch ended = new CountDownLatch(1);
    private volatile Call active;
    private volatile boolean cancelled;
    private volatile boolean sending;
    private volatile boolean invalidBody;
    private boolean missingUsage;

    public OpenAiTransport(String baseUrl, String apiKey, String remoteModel, Duration connectTimeout,
            Duration responseTimeout, Duration idleTimeout, Duration totalTimeout, int maxResponseBytes) {
        this.remoteModel = remoteModel;
        var base = HttpUrl.get(baseUrl);
        checkTarget(base, apiKey);
        http = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY).dns(OpenAiTransport::resolve)
                .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                .connectTimeout(connectTimeout).readTimeout(responseTimeout)
                .writeTimeout(responseTimeout).callTimeout(totalTimeout)
                .eventListener(new EventListener() {
                    @Override public void callStart(Call call) {
                        active = call;
                        if (cancelled) call.cancel();
                    }
                    @Override public void requestHeadersStart(Call call) { sending = true; }
                    @Override public void callEnd(Call call) { ended.countDown(); }
                    @Override public void callFailed(Call call, IOException e) { ended.countDown(); }
                })
                .addInterceptor(chain -> {
                    var request = chain.request();
                    var response = chain.proceed(request.newBuilder()
                            .method(request.method(), oneShot(request.body())).build());
                    try {
                        var body = limited(response.body(), maxResponseBytes, idleTimeout);
                        if (response.isSuccessful() && request.url().encodedPath().endsWith("/embeddings")) {
                            body = embeddingBody(body);
                        }
                        return response.newBuilder().body(body).build();
                    } catch (RuntimeException | IOException error) {
                        response.close();
                        throw error;
                    }
                }).build();
        var builder = OpenAIOkHttpClient.builder().baseUrl(baseUrl).okHttpClient(http)
                .maxRetries(0).logLevel(LogLevel.OFF).streamHandlerExecutor(Thread::startVirtualThread);
        if (apiKey == null) {
            // Explicitly suppress Authorization. Never look up a default credential from the environment.
            builder.apiKey("unused").removeHeaders("Authorization");
        } else {
            builder.apiKey(apiKey);
        }
        sdk = builder.build();
    }

    // Validation of the deployment allowlist happens before constructing the client. DNS names
    // must resolve exclusively to public addresses at the connection itself, with no second lookup.
    private static void checkTarget(HttpUrl base, String apiKey) {
        InetAddress literal;
        try {
            literal = InetAddress.ofLiteral(base.host());
        } catch (IllegalArgumentException notLiteral) {
            if (!base.isHttps() || apiKey == null) throw invalid();
            return;
        }
        if (literal.isLoopbackAddress()) return; // Allowed only by the in-process test fixture.
        if (literal.isSiteLocalAddress() || (literal.getAddress()[0] & 0xfe) == 0xfc && literal.getAddress().length == 16) {
            if (!base.isHttps() && apiKey != null) throw invalid();
        } else if (!base.isHttps() || apiKey == null || !isPublic(literal)) {
            throw invalid();
        }
    }

    private static List<InetAddress> resolve(String host) throws UnknownHostException {
        try {
            return List.of(InetAddress.ofLiteral(host));
        } catch (IllegalArgumentException notLiteral) {
            var resolved = List.of(InetAddress.getAllByName(host));
            if (!resolved.stream().allMatch(OpenAiTransport::isPublic)) {
                throw new UnknownHostException("Unapproved network address");
            }
            return resolved;
        }
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isSiteLocalAddress()
                || address.isLinkLocalAddress() || address.isMulticastAddress()) return false;
        byte[] ip = address.getAddress();
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        if (ip.length == 16) {
            // Global unicast only, excluding transition, documentation and reserved prefixes.
            return (a & 0xe0) == 0x20 && !(a == 0x20 && b == 1 && (c < 2 || c == 13 && (ip[3] & 255) == 184))
                    && !(a == 0x20 && b == 2) && !(a == 0x3f && b == 255 && c < 16);
        }
        return a != 0 && a < 224 && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && (b == 0 && (c == 0 || c == 2) || b == 88 && c == 99))
                && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
                && !(a == 203 && b == 0 && c == 113);
    }

    // Even with connection retries disabled, OkHttp may repeat a 503 with Retry-After: 0.
    private static RequestBody oneShot(RequestBody body) {
        return new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public MediaType contentType() { return body.contentType(); }
            @Override public long contentLength() throws IOException { return body.contentLength(); }
            @Override public void writeTo(BufferedSink sink) throws IOException { body.writeTo(sink); }
        };
    }

    private ResponseBody limited(ResponseBody body, int maxBytes, Duration idle) {
        var source = new ForwardingSource(body.source()) {
            long size;
            @Override public long read(Buffer sink, long count) throws IOException {
                long n = super.read(sink, Math.min(count, maxBytes - size + 1));
                if (n > 0) {
                    if (size == 0) timeout().timeout(idle.toNanos(), TimeUnit.NANOSECONDS);
                    size += n;
                    if (size > maxBytes) {
                        invalidBody = true;
                        throw new IOException("Response limit");
                    }
                }
                return n;
            }
        };
        return ResponseBody.create(Okio.buffer(source), body.contentType(), -1);
    }

    // Spring AI 2.1 requires usage even on compatible endpoints that omit it. The substitute
    // is for decoding only. Never report these zeroes to callers or to the database.
    private ResponseBody embeddingBody(ResponseBody body) throws IOException {
        byte[] bytes = body.bytes();
        var root = JSON.readTree(bytes);
        if (!(root instanceof ObjectNode object) || !root.path("data").isArray()) throw invalid();
        for (var item : root.path("data")) {
            if (!item.path("index").isIntegralNumber() || !item.path("index").canConvertToInt()) throw invalid();
        }
        if (!root.hasNonNull("usage")) {
            missingUsage = true;
            object.putObject("usage").put("prompt_tokens", 0).put("total_tokens", 0);
            bytes = JSON.writeValueAsBytes(object);
        }
        return ResponseBody.create(bytes, body.contentType());
    }

    public Output chat(List<ModelGateway.Message> messages, Consumer<String> onChunk) {
        return execute(() -> {
            var options = OpenAiChatOptions.builder().model(remoteModel).maxRetries(0).streamUsage(true).build();
            var model = OpenAiChatModel.builder().openAiClient(sdk).openAiClientAsync(sdk.async())
                    .options(options).build();
            var prompt = new Prompt(messages.stream().map(OpenAiTransport::message).toList());
            var result = new ChatResult();
            if (onChunk == null) {
                result.accept(model.call(prompt), null);
            } else {
                model.stream(prompt).doOnNext(response -> result.accept(response, onChunk)).blockLast();
            }
            if (!result.complete || !result.receivedText) throw new Failure(2013, false, Duration.ZERO, true);
            return new Output(result.text, List.of(), result.inputTokens, result.outputTokens);
        });
    }

    private static Message message(ModelGateway.Message m) {
        return switch (m.role()) {
            case "user" -> new UserMessage(m.text());
            case "system" -> new SystemMessage(m.text());
            case "assistant" -> new AssistantMessage(m.text());
            default -> throw invalid();
        };
    }

    private static final class ChatResult {
        String text;
        Long inputTokens;
        Long outputTokens;
        boolean receivedText;
        boolean complete;

        void accept(ChatResponse response, Consumer<String> onChunk) {
            var usage = response.getMetadata().getUsage();
            // Empty streamed usage is synthesized as all-zero counts by OpenAiChatModel.
            if (usage != null && !(usage instanceof EmptyUsage)
                    && (onChunk == null || usage.getTotalTokens() > 0)) {
                inputTokens = tokens(usage.getPromptTokens());
                outputTokens = tokens(usage.getCompletionTokens());
            }
            var generation = response.getResult();
            if (generation == null) return;
            if (response.getResults().size() != 1 || response.hasToolCalls()) throw invalid();
            String finish = generation.getMetadata().getFinishReason();
            if (finish != null && !finish.isEmpty()) {
                if (!finish.equalsIgnoreCase("stop") && !finish.equalsIgnoreCase("length")) throw invalid();
                complete = true;
            }
            String delta = generation.getOutput().getText();
            if (delta != null && !delta.isEmpty()) {
                receivedText = true;
                if (onChunk == null) text = delta;
                else onChunk.accept(delta);
            }
        }
    }

    public Output embed(List<String> texts) {
        return execute(() -> {
            var options = OpenAiEmbeddingOptions.builder().model(remoteModel).maxRetries(0)
                    .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT).build();
            var model = OpenAiEmbeddingModel.builder().openAiClient(sdk).options(options).build();
            var response = model.call(new EmbeddingRequest(texts, null));
            if (texts.isEmpty() || response.getResults().size() != texts.size()) throw invalid();
            var vectors = new float[texts.size()][];
            int dimension = 0;
            for (var item : response.getResults()) {
                int index = item.getIndex();
                float[] vector = item.getOutput();
                if (index < 0 || index >= vectors.length || vectors[index] != null || vector.length == 0
                        || dimension != 0 && vector.length != dimension) throw invalid();
                for (float value : vector) if (!Float.isFinite(value)) throw invalid();
                vectors[index] = vector;
                dimension = vector.length;
            }
            var usage = response.getMetadata().getUsage();
            return new Output(null, List.copyOf(Arrays.asList(vectors)),
                    missingUsage ? null : tokens(usage.getPromptTokens()), null);
        });
    }

    private static Long tokens(Integer n) {
        if (n == null) return null;
        if (n < 0) throw invalid();
        return n.longValue();
    }

    private static Failure invalid() {
        return new Failure(2010, false, Duration.ZERO, false);
    }

    private <T> T execute(Supplier<T> operation) {
        try {
            if (cancelled) throw new Failure(2013, false, Duration.ZERO, false);
            return operation.get();
        } catch (RuntimeException error) {
            // Do not propagate provider messages, request data, or the exception cause.
            if (invalidBody) throw invalid();
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof Failure failure) throw failure;
                if (cause instanceof OpenAIServiceException response) throw failure(response);
                if (cause instanceof InterruptedIOException) {
                    throw new Failure(2012, !sending && !cancelled, Duration.ZERO, sending);
                }
                if (cause instanceof ConnectException || cause instanceof NoRouteToHostException) {
                    throw new Failure(2011, !sending && !cancelled, Duration.ZERO, sending);
                }
                // The SDK wraps its JSON parsing errors as IOExceptions, too.
                if (cause instanceof com.fasterxml.jackson.core.JsonProcessingException) throw invalid();
                if (cause instanceof IOException && sending) {
                    throw new Failure(2013, false, Duration.ZERO, true);
                }
            }
            throw invalid();
        }
    }

    private static String errorField(Supplier<java.util.Optional<String>> field) {
        try {
            return field.get().orElse("").toLowerCase(Locale.ROOT);
        } catch (OpenAIInvalidDataException malformed) {
            return "";
        }
    }

    private static Failure failure(OpenAIServiceException response) {
        int status = response.statusCode();
        Duration retry = retryAfter(response.headers().values("Retry-After"));
        if (status == 401 || status == 403) return new Failure(2008, false, Duration.ZERO, false);
        if (status == 429) {
            String code = errorField(response::code);
            String type = errorField(response::type);
            if (code.contains("quota") || type.contains("quota") || code.contains("billing")
                    || code.contains("spend_limit") || code.contains("credit")) {
                return new Failure(2009, false, Duration.ZERO, false);
            }
            boolean temporary = "rate_limit_exceeded".equals(code) || "rate_limit_exceeded".equals(type);
            return new Failure(2006, temporary, retry, false);
        }
        if (status >= 500) {
            return new Failure(2011, status == 500 || status == 502 || status == 503, retry, false);
        }
        return invalid();
    }

    private static Duration retryAfter(List<String> values) {
        if (values.isEmpty()) return Duration.ZERO;
        String value = values.getFirst().trim();
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value)));
        } catch (NumberFormatException ex) {
            try {
                Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration delay = Duration.between(Instant.now(), at);
                return delay.isNegative() ? Duration.ZERO : delay;
            } catch (DateTimeParseException unused) {
                return Duration.ZERO;
            }
        }
    }

    public void cancel() {
        cancelled = true;
        // A streaming call may already have left the dispatcher's queue.
        var call = active;
        if (call != null) call.cancel();
    }

    @Override
    public void close() {
        cancel();
        sdk.close();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
        if (active != null) {
            boolean interrupted = false;
            while (ended.getCount() != 0) {
                try {
                    ended.await();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
