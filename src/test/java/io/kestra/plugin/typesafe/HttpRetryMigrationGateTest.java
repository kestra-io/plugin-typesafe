package io.kestra.plugin.typesafe;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retains the five Stage 2 core-API characterization cases. These now document
 * maintainer-approved policy semantics and the need for worker interruption.
 */
@KestraTest
class HttpRetryMigrationGateTest {
    @Inject
    private RunContextFactory runContextFactory;

    private WireMockServer server;

    @BeforeEach
    void startServer() {
        server = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void fourCoreAttemptsStillSendEightPostRequestsFor429() throws Exception {
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(429)));

        try (var client = new HttpClient(runContextFactory.of(), options(fastPolicy()))) {
            var failure = assertThrows(HttpClientResponseException.class, () -> client.request(request(), String.class));
            assertEquals(429, failure.getResponse().getStatus().getCode());
            server.verify(8, postRequestedFor(urlEqualTo("/v1/systemone")));
        }
    }

    @Test
    void coreDoesNotApplyEitherRetryAfterHeaderTo529() {
        server.stubFor(
            post(urlEqualTo("/v1/systemone")).inScenario("core-header")
                .whenScenarioStateIs("Started")
                .willReturn(
                    aResponse().withStatus(529)
                        .withHeader("Retry-After", "30")
                        .withHeader("retry-after-ms", "30000")
                )
                .willSetStateTo("recovered")
        );
        server.stubFor(
            post(urlEqualTo("/v1/systemone")).inScenario("core-header")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(200).withBody("ok"))
        );

        // The request returns before either server-directed thirty-second delay.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
        {
            try (var client = new HttpClient(runContextFactory.of(), options(fastPolicy()))) {
                assertEquals("ok", client.request(request(), String.class).getBody());
                server.verify(2, postRequestedFor(urlEqualTo("/v1/systemone")));
            }
        });
    }

    @Test
    void globalStatusListDoesNotEnablePostRetries() throws Exception {
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(529)));
        var globalOnly = HttpConfiguration.builder()
            .retry(fastPolicy())
            .retryOnStatusCodes(Property.ofValue(List.of(429, 529)))
            .build();

        try (var client = new HttpClient(runContextFactory.of(), globalOnly)) {
            assertThrows(HttpClientResponseException.class, () -> client.request(request(), String.class));
            server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
        }
    }

    @Test
    void coreDoesNotRetryNonRetryableStatus() throws Exception {
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(401)));

        try (var client = new HttpClient(runContextFactory.of(), options(fastPolicy()))) {
            var failure = assertThrows(HttpClientResponseException.class, () -> client.request(request(), String.class));
            assertEquals(401, failure.getResponse().getStatus().getCode());
            server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
        }
    }

    @Test
    void closingClientAndSettingKillFlagDoesNotCancelCoreRetryWait() throws Exception {
        server.stubFor(
            post(urlEqualTo("/v1/systemone"))
                .willReturn(aResponse().withStatus(529).withHeader("retry-after-ms", "120000"))
        );
        Evaluate task = Evaluate.builder().id("retry-gate").type(Evaluate.class.getName()).build();
        // Even if a header decorator supplies the sixty-second delay, the core
        // wait still needs worker interruption. Use a fixed sixty-second initial
        // backoff here to isolate cancellation without a Failsafe dependency.
        Exponential candidate = Exponential.builder()
            .interval(Duration.ofSeconds(60))
            .maxInterval(Duration.ofSeconds(80))
            .maxAttempts(4)
            .build();

        try (var client = new HttpClient(runContextFactory.of(), options(candidate))) {
            var result = new FutureTask<>(() -> client.request(request(), String.class));
            Thread worker = Thread.ofPlatform().daemon(true).start(result);
            try {
                awaitRetryWait(worker);
                task.kill();
                // This is the same client-close operation performed by the task's
                // production kill method; the test does not access activeClient.
                client.close();
                assertTrue(task.isKilled());
                assertThrows(TimeoutException.class, () -> result.get(2, TimeUnit.SECONDS));
                server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
            } finally {
                worker.interrupt();
                worker.join(5000);
                assertFalse(worker.isAlive());
            }
        }
    }

    private void awaitRetryWait(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (server.getAllServeEvents().size() == 1 && worker.getState() == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Core did not enter the retry wait");
    }

    private HttpRequest request() {
        return HttpRequest.builder()
            .uri(URI.create(server.baseUrl() + "/v1/systemone"))
            .method("POST")
            .body(HttpRequest.StringRequestBody.builder().content("{}").contentType("application/json").build())
            .build();
    }

    private static HttpConfiguration options(Exponential policy) {
        return HttpConfiguration.builder()
            .retry(policy)
            .retryOnStatusCodesByMethod(Property.ofValue(Map.of("POST", List.of(429, 529))))
            .retryableTransportFailureMethods(Property.ofValue(List.of("POST")))
            .build();
    }

    private static Exponential fastPolicy() {
        return Exponential.builder()
            .interval(Duration.ofMillis(10))
            .delayFactor(2.0)
            .maxInterval(Duration.ofMillis(80))
            .maxAttempts(4)
            .build();
    }
}
