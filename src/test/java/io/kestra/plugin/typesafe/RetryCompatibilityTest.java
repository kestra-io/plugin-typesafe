package io.kestra.plugin.typesafe;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.exceptions.KilledException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.HttpClientRequestException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.tasks.retrys.Constant;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Stage 2's eleven cases retained with maintainer-approved Stage 3 expectations.
 * Failures are now injected through public RequestBody.to(), inside the actual
 * core client execution. No retry loop, DNS resolver, or private API is mocked.
 * Original expectations and approved changes are recorded in the review note.
 */
@KestraTest
class RetryCompatibilityTest {
    private static final String SUCCESS_BODY = """
        {"model":"test-model","answers":{"urgent":{"type":"noul","noul":0.9}}}
        """;
    private static final Map<String, Question> QUESTIONS = Map.of(
        "urgent", Question.builder().type(QuestionType.NOUL).instructions("Is this urgent?").build()
    );

    @Inject
    private RunContextFactory runContextFactory;

    private WireMockServer server;

    @BeforeEach
    void startServer() {
        server = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        server.start();
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(200).withBody(SUCCESS_BODY)));
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void tlsHandshakeFailureIsNotRetriedByCore() throws Exception {
        var failure = new SSLHandshakeException("handshake failed");
        try (var client = client(failure)) {
            var thrown = assertThrows(HttpClientRequestException.class, () -> evaluate(task(), client));
            assertSame(failure, thrown.getCause());
            assertEquals(1, client.attempts.get());
        }
    }

    @Test
    void temporaryDnsFailureIsNotRetriedByCore() throws Exception {
        var failure = new UnknownHostException("Temporary failure in name resolution");
        try (var client = client(failure)) {
            var thrown = assertThrows(RuntimeException.class, () -> evaluate(task(), client));
            assertSame(failure, thrown.getCause());
            assertEquals(1, client.attempts.get());
        }
    }

    @Test
    void postConnectionResetIsStillRetried() throws Exception {
        try (var client = client(new SocketException("connection reset"))) {
            assertEquals("test-model", evaluate(task(), client).getModel());
            assertEquals(2, client.attempts.get());
        }
    }

    @Test
    void untrustedLocalTlsEndpointFailsAfterOneCoreAttempt() throws Exception {
        var tlsServer = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort().dynamicHttpsPort());
        tlsServer.start();
        try (var client = client()) {
            var thrown = assertThrows(
                HttpClientRequestException.class, () -> task().evaluateState(
                    runContextFactory.of(), client, ("https://localhost:" + tlsServer.httpsPort()), "test-key", "test-model", "urgent", QUESTIONS
                )
            );
            assertInstanceOf(SSLHandshakeException.class, thrown.getCause());
            assertEquals(1, client.attempts.get());
        } finally {
            tlsServer.stop();
        }
    }

    @Test
    void runtimeWrappedDnsFailureIsPropagatedAfterOneAttempt() throws Exception {
        var failure = new RuntimeException(new UnknownHostException("host.invalid"));
        try (var client = client(failure)) {
            assertSame(failure, assertThrows(RuntimeException.class, () -> evaluate(task(), client)));
            assertEquals(1, client.attempts.get());
        }
    }

    @Test
    void wrappedReadTimeoutIsStillNotRetried() throws Exception {
        var failure = new SocketTimeoutException("read timed out");
        try (var client = client(failure)) {
            assertSame(failure, assertThrows(RuntimeException.class, () -> evaluate(task(), client)).getCause());
            assertEquals(1, client.attempts.get());
        }
    }

    @Test
    void nonHandshakeSslFailureIsStillNotRetried() throws Exception {
        var failure = new SSLException("TLS record failure");
        try (var client = client(failure)) {
            assertSame(failure, assertThrows(RuntimeException.class, () -> evaluate(task(), client)).getCause());
            assertEquals(1, client.attempts.get());
        }
    }

    @Test
    void neitherRetryHeaderOverridesConfiguredCoreBackoff() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
        {
            server.stubFor(
                post(urlEqualTo("/v1/systemone")).inScenario("headers")
                    .whenScenarioStateIs("Started")
                    .willReturn(aResponse().withStatus(529).withHeader("retry-after-ms", "30000").withHeader("Retry-After", "30"))
                    .willSetStateTo("recovered")
            );
            server.stubFor(
                post(urlEqualTo("/v1/systemone")).inScenario("headers")
                    .whenScenarioStateIs("recovered").willReturn(aResponse().withStatus(200).withBody(SUCCESS_BODY))
            );
            try (var client = client()) {
                assertEquals("test-model", evaluate(task(), client).getModel());
                assertEquals(2, client.attempts.get());
            }
        });
    }

    @Test
    void removedPluginCeilingDoesNotCreateAnyHeaderWait() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
        {
            server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(529).withHeader("retry-after-ms", "120000")));
            try (var client = client()) {
                assertEquals(529, assertThrows(TypeSafeException.class, () -> evaluate(task(), client)).getStatusCode());
                assertEquals(4, client.attempts.get());
                server.verify(4, postRequestedFor(urlEqualTo("/v1/systemone")));
            }
        });
    }

    @Test
    void workerInterruptionCancelsCoreWaitAndMapsToKilled() throws Exception {
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(529)));
        Evaluate task = task();
        try (
            var client = new ScriptedClient(
                runContextFactory.of(), AbstractTypeSafe.defaultOptions().toBuilder()
                    .retry(Constant.builder().interval(Duration.ofSeconds(30)).maxAttempts(4).build()).build()
            )
        ) {
            var result = new FutureTask<>(() -> evaluate(task, client));
            Thread worker = Thread.ofPlatform().daemon(true).start(result);
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (
                    (server.getAllServeEvents().isEmpty() || worker.getState() != Thread.State.TIMED_WAITING)
                        && System.nanoTime() < deadline
                ) {
                    Thread.sleep(10);
                }
                assertEquals(Thread.State.TIMED_WAITING, worker.getState());
                task.kill();
                worker.interrupt();
                var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
                assertInstanceOf(KilledException.class, failure.getCause());
                assertEquals(1, client.attempts.get());
            } finally {
                worker.interrupt();
                worker.join(5000);
                assertFalse(worker.isAlive());
            }
        }
    }

    @Test
    void mixedStatusAndSocketFailuresShareFourCoreAttempts() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
        {
            // Attempts 1/3/4 reach WireMock; attempt 2 fails during public body conversion.
            server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(529).withHeader("Retry-After", "120")));
            try (var client = client(null, new SocketException("reset"))) {
                var failure = assertThrows(TypeSafeException.class, () -> evaluate(task(), client));
                assertEquals(529, failure.getStatusCode());
                assertInstanceOf(io.kestra.core.http.client.HttpClientResponseException.class, failure.getCause());
                assertEquals(4, client.attempts.get());
                server.verify(3, postRequestedFor(urlEqualTo("/v1/systemone")));
            }
        });
    }

    @Test
    void connectionRefusedIsRetriedForPost() throws Exception {
        try (var client = client(new ConnectException("Connection refused"))) {
            assertEquals("test-model", evaluate(task(), client).getModel());
            assertEquals(2, client.attempts.get());
        }
    }

    private ScriptedClient client(Exception... failures) throws IllegalVariableEvaluationException {
        return new ScriptedClient(
            runContextFactory.of(), AbstractTypeSafe.defaultOptions().toBuilder()
                .retry(Constant.builder().interval(Duration.ofMillis(20)).maxAttempts(4).build()).build(),
            failures
        );
    }

    private static Evaluate task() {
        return Evaluate.builder().id("retry-compatibility").type(Evaluate.class.getName()).build();
    }

    private TypeSafeResponse evaluate(Evaluate task, ScriptedClient client) throws Exception {
        return task.evaluateState(runContextFactory.of(), client, server.baseUrl(), "test-key", "test-model", "urgent", QUESTIONS);
    }

    private static final class ScriptedClient extends HttpClient {
        private final Deque<Exception> failures = new java.util.LinkedList<>();
        private final AtomicInteger attempts = new AtomicInteger();

        private ScriptedClient(RunContext runContext, HttpConfiguration options, Exception... failures) throws IllegalVariableEvaluationException {
            super(runContext, options);
            this.failures.addAll(java.util.Arrays.asList(failures));
        }

        @Override
        public <T> HttpResponse<T> request(HttpRequest request, Class<T> responseType) throws HttpClientException, IllegalVariableEvaluationException {
            assertEquals("POST", request.getMethod());
            HttpRequest.RequestBody body = new HttpRequest.RequestBody() {
                @Override
                public org.apache.hc.core5.http.HttpEntity to() throws IOException {
                    attempts.incrementAndGet();
                    if (!failures.isEmpty()) {
                        Exception failure = failures.removeFirst();
                        if (failure instanceof IOException io) {
                            throw io;
                        }
                        if (failure instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                    }
                    return request.getBody().to();
                }

                @Override
                public Object getContent() {
                    return request.getBody().getContent();
                }

                @Override
                public Charset getCharset() {
                    return request.getBody().getCharset();
                }

                @Override
                public String getContentType() {
                    return request.getBody().getContentType();
                }
            };
            return super.request(HttpRequest.of(request.getUri(), request.getMethod(), body, request.getHeaders().map()), responseType);
        }
    }
}
