package io.kestra.plugin.typesafe;

import java.io.IOException;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.exceptions.KilledException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientRequestException;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.executions.metrics.Counter;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

/**
 * Shared base for the TypeSafe tasks: authentication, request building, status-dispatched
 * errors, configurable core HTTP retries, and cooperative cancellation.
 */
@SuperBuilder
@Getter
@NoArgsConstructor
public abstract class AbstractTypeSafe extends Task {
    protected static final String DEFAULT_BASE_URL = "https://api.typesafe.ai";
    protected static final String DEFAULT_MODEL = "jev-latest";

    private static final int MAX_ATTEMPTS = 4;
    protected static final String HTTP_RETRY_DESCRIPTION = "Optional options.retry defaults to exponential retries for POST HTTP 429 and 529: "
        + "four total core-policy attempts, one-second initial delay, factor two, and an eight-second maximum interval. "
        + "Apache automatic retries remain active, so persistent 429 can issue eight actual requests. "
        + "The plugin no longer honors Retry-After or retry-after-ms; core backoff applies instead. "
        + "Apache still honors standard Retry-After for its own 429/503 retry. "
        + "Set options.retry.maxAttempts to 1 for one core attempt; Apache may still retry. ";

    /**
     * Kestra 1.3.51 applies one configured core retry policy above Apache HttpClient's
     * automatic retry. Four core attempts can therefore issue eight HTTP requests for
     * persistent 429 responses; 529 is retried only by core, and 503 only by Apache
     * unless configured otherwise. The plugin adds no retry loop or header delay.
     * Apache still honors standard Retry-After on its own 429/503 retry; core uses
     * configured backoff and ignores Retry-After and retry-after-ms.
     */
    @Schema(
        title = "HTTP client options",
        description = "Optional HTTP configuration shared by Evaluate and EvaluateBatch. When options.retry is omitted, "
            + "POST responses 429 and 529 use exponential backoff with four total core-policy attempts, "
            + "a one-second initial delay, factor two, and an eight-second maximum interval. "
            + "Set options.retry to a constant, exponential or random policy; maxAttempts: 1 disables core retries. "
            + "Apache's automatic retry remains active, so persistent 429 can issue eight HTTP requests with the default policy "
            + "and two even with maxAttempts: 1. The plugin no longer applies Retry-After or retry-after-ms delays; "
            + "Apache still handles standard Retry-After for its own 429/503 retry. "
            + "Defaults are 30-second connect and 120-second read timeouts. "
            + "POST transport retries are enabled, but core excludes TLS handshake and runtime-wrapped DNS failures. "
            + "Worker interruption cancels retry sleeps. Use retryOnStatusCodesByMethod.POST to override POST statuses."
    )
    @PluginProperty(group = "advanced")
    @JsonDeserialize(using = TypeSafeHttpConfigurationDeserializer.class)
    protected HttpConfiguration options;

    @Schema(
        title = "TypeSafe API key",
        description = """
            Bearer token sent in the `Authorization` header. Required for the default hosted endpoint; optional for compatible endpoints that accept unauthenticated requests (for example Ollama). Optional since plugin 1.1.2: earlier versions reject a missing value with `apiKey: must not be null`. Store it as a secret.
            """
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    protected Property<String> apiKey;

    @Schema(
        title = "TypeSafe base URL",
        description = """
            Base URL of the TypeSafe API, or of a TypeSafe-compatible server. Defaults to `https://api.typesafe.ai`.
            """
    )
    @PluginProperty(group = "connection")
    @lombok.Builder.Default
    protected Property<String> baseUrl = Property.ofValue(DEFAULT_BASE_URL);

    @Schema(
        title = "Model",
        description = """
            The model that handles the request, e.g. `jev-latest`. The response reports the versioned model id that answered.
            """
    )
    @PluginProperty(group = "main")
    @lombok.Builder.Default
    protected Property<String> model = Property.ofValue(DEFAULT_MODEL);

    @Schema(
        title = "Questions",
        description = """
            A map of typed questions, keyed by an id you choose; answers come back under the same ids.
            """
    )
    @NotNull
    @PluginProperty(
        group = "main",
        additionalProperties = Question.class
    )
    protected Property<Map<String, Question>> questions;

    @Getter(AccessLevel.NONE)
    private final AtomicBoolean killed = new AtomicBoolean(false);

    @Getter(AccessLevel.NONE)
    private final AtomicReference<HttpClient> activeClient = new AtomicReference<>();

    /**
     * Requests cancellation of in-flight work. Satisfies {@link io.kestra.core.models.WorkerJobLifecycle#kill()}
     * for subclasses implementing {@code RunnableTask}; declared here so cancellation resources
     * can be shared.
     *
     * <p>
     * Cooperative cancellation: this only sets the {@code killed} flag and closes the shared
     * HTTP client (which unblocks the synchronous Apache-based calls used by {@link #evaluateState}).
     * It deliberately does not interrupt any thread: the worker interrupts the run thread after
     * {@code kill()} returns, and the run thread observes cancellation via {@link #isKilled()} /
     * {@link #checkKilled()}, the interrupt flag, or the closed client. Touching futures or the
     * batch executor here would race with the run thread's own bookkeeping, so {@code EvaluateBatch}
     * lets the interrupted {@code Future.get()} unwind and shuts down in its existing {@code finally} block.
     */
    public void kill() {
        killed.set(true);
        releaseClient();
        onKill();
    }

    /**
     * Extension point for subclasses holding additional cancellable resources (e.g. executors).
     */
    protected void onKill() {
        // no-op by default
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    protected boolean isKilled() {
        return killed.get() || Thread.currentThread().isInterrupted();
    }

    protected void checkKilled() {
        if (isKilled()) {
            throw new KilledException("TypeSafe task was killed.");
        }
    }

    protected HttpClient newClient(RunContext runContext) throws IllegalVariableEvaluationException {
        HttpClient client = new HttpClient(runContext, effectiveOptions());
        activeClient.set(client);
        return client;
    }

    static HttpConfiguration defaultOptions() {
        return HttpConfiguration.builder()
            .retry(retryPolicy())
            .retryOnStatusCodesByMethod(Property.ofValue(Map.of("POST", List.of(429, 529))))
            .retryableTransportFailureMethods(Property.ofValue(List.of("POST")))
            .timeout(
                TimeoutConfiguration.builder()
                    .connectTimeout(Property.ofValue(Duration.ofSeconds(30)))
                    .readIdleTimeout(Property.ofValue(Duration.ofSeconds(120)))
                    .build()
            )
            .build();
    }

    /**
     * YAML/JSON options receive defaults only for omitted fields during deserialization.
     * A supplied Java HttpConfiguration is already fully built: its non-null values,
     * including core's one-attempt policy, are respected without equality heuristics.
     */
    HttpConfiguration effectiveOptions() {
        if (options == null) {
            return defaultOptions();
        }
        var defaults = defaultOptions();
        var timeout = options.getTimeout();
        return options.toBuilder()
            .retry(options.getRetry() == null ? defaults.getRetry() : options.getRetry())
            .retryOnStatusCodesByMethod(
                options.getRetryOnStatusCodesByMethod() == null
                    ? defaults.getRetryOnStatusCodesByMethod()
                    : options.getRetryOnStatusCodesByMethod()
            )
            .timeout(
                TimeoutConfiguration.builder()
                    .connectTimeout(
                        timeout == null || timeout.getConnectTimeout() == null
                            ? defaults.getTimeout().getConnectTimeout()
                            : timeout.getConnectTimeout()
                    )
                    .readIdleTimeout(
                        timeout == null || timeout.getReadIdleTimeout() == null
                            ? defaults.getTimeout().getReadIdleTimeout()
                            : timeout.getReadIdleTimeout()
                    )
                    .build()
            )
            .build();
    }

    protected void releaseClient() {
        HttpClient client = activeClient.getAndSet(null);
        if (client != null) {
            try {
                client.close();
            } catch (IOException e) {
                // best effort on cancellation paths
            }
        }
    }

    /**
     * Validates rendered question definitions before any HTTP call is made.
     *
     * @throws IllegalArgumentException if the map is empty or any question is invalid
     */
    protected void validateQuestions(Map<String, Question> rendered) {
        if (rendered == null || rendered.isEmpty()) {
            throw new IllegalArgumentException("Invalid questions: at least one question is required. Fix: add one or more entries to 'questions'.");
        }
        rendered.forEach((id, question) ->
        {
            if (question == null) {
                throw new IllegalArgumentException("Invalid question '" + id + "': the question definition is empty. Fix: set 'type' and 'instructions' for '" + id + "'.");
            }
            question.validate(id);
        });
    }

    /**
     * Evaluates one state against the given questions with retries and status-dispatched errors.
     *
     * @return the parsed API response
     * @throws TypeSafeException on API errors, exhausted retries, or malformed responses
     */
    protected TypeSafeResponse evaluateState(
        RunContext runContext,
        HttpClient client,
        String baseUrl,
        String apiKey,
        String model,
        Object state,
        Map<String, Question> questions) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("state", state);
        body.put("model", model);
        Map<String, Object> apiQuestions = new LinkedHashMap<>();
        questions.forEach((id, question) -> apiQuestions.put(id, question.toApiMap()));
        body.put("questions", apiQuestions);

        var requestBuilder = HttpRequest.builder()
            .uri(URI.create(normalizeBaseUrl(baseUrl) + "/v1/systemone"))
            .method("POST");

        if (apiKey != null && !apiKey.isBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer " + apiKey);
        }

        var request = requestBuilder.addHeader("Content-Type", "application/json")
            .body(
                HttpRequest.StringRequestBody.builder()
                    .contentType("application/json")
                    .charset(java.nio.charset.StandardCharsets.UTF_8)
                    .content(serializeRequestBody(body))
                    .build()
            )
            .build();

        runContext.logger().debug("Evaluating {} question(s) with model '{}'.", questions.size(), model);

        checkKilled();
        HttpResponse<String> response;
        try {
            // Core owns all policy attempts. Apache's automatic retry remains underneath.
            response = client.request(request, String.class);
            if (response.getStatus().getCode() >= 400) {
                throw new HttpClientResponseException(
                    "Failed http request with response code '" + response.getStatus().getCode() + "'", response
                );
            }
        } catch (Exception e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (isKilled() && isKillRelated(e)) {
                throw new KilledException("TypeSafe task was killed.");
            }
            if (e instanceof HttpClientResponseException responseException) {
                throw mapStatusError(responseException);
            }
            throw e;
        }

        String responseBody = response.getBody();
        if (responseBody == null || responseBody.isBlank()) {
            throw new TypeSafeException(
                response.getStatus().getCode(),
                "TypeSafe API returned an empty response body (HTTP " + response.getStatus().getCode() + "). Fix: retry the task; if the problem persists, contact TypeSafe support."
            );
        }

        try {
            TypeSafeResponse typeSafeResponse = JacksonMapper.ofJson().readValue(responseBody, TypeSafeResponse.class);
            // Check for missing answers in successful response
            if (typeSafeResponse.getAnswers() == null || typeSafeResponse.getAnswers().isEmpty()) {
                throw new TypeSafeException(
                    response.getStatus().getCode(),
                    "TypeSafe API returned a successful response but with no answers. Fix: ensure the request includes at least one valid question."
                );
            }
            return typeSafeResponse;
        } catch (JsonProcessingException e) {
            throw new TypeSafeException(
                response.getStatus().getCode(),
                "TypeSafe API returned a malformed response body that could not be parsed as JSON (HTTP " + response.getStatus().getCode()
                    + "). Fix: retry the task; if the problem persists, contact TypeSafe support.",
                e
            );
        }
    }

    /**
     * Returns true when the throwable (or any cause in its chain) looks like a transport failure
     * caused by closing the shared client or interrupting the thread during cancellation.
     */
    private boolean isKillRelated(Throwable err) {
        for (Throwable current = err; current != null; current = current.getCause()) {
            if (
                current instanceof KilledException
                    || current instanceof InterruptedException
                    || current instanceof java.io.InterruptedIOException
                    || current instanceof java.nio.channels.ClosedChannelException
                    || current instanceof java.nio.channels.ClosedByInterruptException
                    || current instanceof java.nio.channels.AsynchronousCloseException
            ) {
                return true;
            }
            if (
                current instanceof HttpClientRequestException
                    || current instanceof SocketException
                    || current instanceof IOException
            ) {
                return true;
            }
            if (current instanceof IllegalStateException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (
                    lower.contains("closed")
                        || lower.contains("close")
                        || lower.contains("shut down")
                        || lower.contains("shutdown")
                        || lower.contains("interrupted")
                        || lower.contains("interrupt")
                        || lower.contains("cancelled")
                        || lower.contains("canceled")
                ) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Normalizes the base URL by stripping any trailing slash to avoid double slashes
     * when appending the API path.
     */
    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return baseUrl;
        }
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    /**
     * Serializes the request body, preserving explicit {@code null} map entries: a Choice option
     * with a {@code null} rubric means "no extra detail", which is different from a missing option.
     * (The default JSON mapper drops null map entries.)
     */
    private static String serializeRequestBody(Map<String, Object> body) {
        try {
            return REQUEST_MAPPER.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize the TypeSafe request body.", e);
        }
    }

    /**
     * JSON mapper that omits null bean properties but keeps explicit {@code null} map entries,
     * mirroring {@code JacksonMapper.ofJsonWithNullValues()} from newer Kestra versions.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper REQUEST_MAPPER = JacksonMapper.ofJson()
        .copy()
        .setDefaultPropertyInclusion(
            com.fasterxml.jackson.annotation.JsonInclude.Value.construct(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL,
                com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS
            )
        );

    protected void emitUsageMetrics(RunContext runContext, long inputTokens, long outputTokens) {
        // Some servers (e.g. Ollama) report 0 for counts they don't track.
        if (inputTokens > 0) {
            runContext.metric(Counter.of("input.tokens", inputTokens));
        }
        if (outputTokens > 0) {
            runContext.metric(Counter.of("output.tokens", outputTokens));
        }
    }

    /** Default core policy: initial attempt plus three retries, with 1/2/4-second delays. */
    static Exponential retryPolicy() {
        return Exponential.builder()
            .interval(Duration.ofSeconds(1))
            .delayFactor(2.0)
            .maxInterval(Duration.ofSeconds(8))
            .maxAttempts(MAX_ATTEMPTS)
            .build();
    }

    private TypeSafeException mapStatusError(HttpClientResponseException e) {
        int status = e.getResponse() != null ? e.getResponse().getStatus().getCode() : -1;
        String detail = responseBodyExcerpt(e);
        Integer maxAttempts = effectiveOptions().getRetry().getMaxAttempts();
        String limit = maxAttempts == null ? "" : " (configured maximum: " + maxAttempts + " attempt(s))";
        return switch (status) {
            case 401 -> new TypeSafeException(
                status,
                "TypeSafe API authentication failed (HTTP 401): missing or invalid API key. Fix: check the 'apiKey' property, e.g. \"{{ secret('TYPESAFE_API_KEY') }}\".",
                e
            );
            case 429, 529 -> new TypeSafeException(
                status,
                "TypeSafe API request failed (HTTP " + status + ")" + limit + ". Detail: " + detail
                    + " Fix: check the API status and rate limits, then retry the task with a lower concurrency.",
                e
            );
            case 422 -> new TypeSafeException(
                status,
                "TypeSafe API rejected the request (HTTP 422): the request body failed validation. Detail: " + detail
                    + " Fix: correct the offending field and retry.",
                e
            );
            default -> new TypeSafeException(
                status,
                "TypeSafe API request failed (HTTP " + status + "). Detail: " + detail
                    + " Fix: retry the task; for repeated 4xx errors, correct the request first.",
                e
            );
        };
    }

    private static String responseBodyExcerpt(HttpClientResponseException e) {
        if (e.getResponse() == null || e.getResponse().getBody() == null) {
            return e.getMessage();
        }
        Object body = e.getResponse().getBody();
        String text = body instanceof byte[] bytes ? new String(bytes) : String.valueOf(body);
        return text.length() > 500 ? text.substring(0, 500) + "…" : text;
    }

    /**
     * Renders the shared properties. The {@code questions} map entries are rendered with their
     * nested {@link Question} fields.
     *
     * <p>
     * The {@code apiKey} may be omitted for custom endpoints that support unauthenticated requests;
     * the default hosted endpoint requires an API key. Optional properties ({@code baseUrl}, {@code model})
     * fall back to their defaults when omitted. A descriptive {@link IllegalArgumentException} is thrown
     * when a required value is missing or an explicitly provided value renders to blank. Blank rendered
     * API keys are treated as absent.
     */
    protected RenderedShared renderShared(RunContext runContext) throws IllegalVariableEvaluationException {
        String rApiKey = this.apiKey == null
            ? null
            : runContext.render(this.apiKey).as(String.class)
                .filter(value -> !value.isBlank())
                .orElse(null);
        String rBaseUrl = this.baseUrl == null
            ? DEFAULT_BASE_URL
            : runContext.render(this.baseUrl).as(String.class)
                .filter(value -> !value.isBlank())
                .orElseThrow(
                    () -> new IllegalArgumentException(
                        "Invalid 'baseUrl': the TypeSafe base URL is empty. Fix: set 'baseUrl' to the API base URL "
                            + "(e.g. \"https://api.typesafe.ai\") or remove it to use the default \"" + DEFAULT_BASE_URL + "\"."
                    )
                );

        if (rApiKey == null && DEFAULT_BASE_URL.equalsIgnoreCase(normalizeBaseUrl(rBaseUrl))) {
            throw new IllegalArgumentException(
                "Invalid 'apiKey': the hosted API at \"" + DEFAULT_BASE_URL + "\" requires an API key. "
                    + "Fix: set 'apiKey' (e.g. \"{{ secret('TYPESAFE_API_KEY') }}\"), "
                    + "or set a custom 'baseUrl' for unauthenticated local endpoints."
            );
        }

        String rModel = this.model == null
            ? DEFAULT_MODEL
            : runContext.render(this.model).as(String.class)
                .filter(value -> !value.isBlank())
                .orElseThrow(
                    () -> new IllegalArgumentException(
                        "Invalid 'model': the model is empty. Fix: set 'model' to the model that handles the request "
                            + "(e.g. `jev-latest`) or remove it to use the default \"" + DEFAULT_MODEL + "\"."
                    )
                );
        Map<String, Question> rQuestions = runContext.render(this.questions).asMap(String.class, Question.class);
        return new RenderedShared(rApiKey, rBaseUrl, rModel, rQuestions);
    }

    protected record RenderedShared(String apiKey, String baseUrl, String model, Map<String, Question> questions) {
    }
}
