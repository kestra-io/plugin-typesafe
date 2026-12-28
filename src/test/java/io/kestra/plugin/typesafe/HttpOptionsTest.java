package io.kestra.plugin.typesafe;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.tasks.retrys.Constant;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.JacksonMapper;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class HttpOptionsTest {
    @Inject
    private RunContextFactory runContextFactory;

    private WireMockServer server;

    @BeforeEach
    void startServer() {
        server = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        server.start();
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(529).withBody("overloaded")));
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void omittedAndEmptyOptionsUsePluginDefaults() throws Exception {
        for (String options : new String[] { null, "{}" }) {
            var config = task(options).effectiveOptions();
            var policy = assertInstanceOf(Exponential.class, config.getRetry());
            assertEquals(4, policy.getMaxAttempts());
            assertEquals(Duration.ofSeconds(1), policy.getInterval());
            assertEquals(2.0, policy.getDelayFactor());
            assertEquals(Duration.ofSeconds(8), policy.getMaxInterval());
            assertTimeouts(config, 30, 120);
            assertEquals(List.of("POST"), runContextFactory.of().render(config.getRetryableTransportFailureMethods()).asList(String.class));
        }
    }

    @Test
    void timeoutOnlyOptionsKeepFourAttemptsAndOtherTimeout() throws Exception {
        var config = task("{\"timeout\":{\"connectTimeout\":\"PT7S\"}}").effectiveOptions();
        assertEquals(4, config.getRetry().getMaxAttempts());
        assertTimeouts(config, 7, 120);
    }

    @Test
    void readTimeoutOnlyKeepsConnectionDefault() throws Exception {
        assertTimeouts(task("{\"timeout\":{\"readIdleTimeout\":\"PT9S\"}}").effectiveOptions(), 30, 9);
    }

    @Test
    void explicitCoreEquivalentOneAttemptIsRespected() throws Exception {
        var task = task("{\"retry\":{\"type\":\"exponential\",\"interval\":\"PT1S\",\"maxInterval\":\"PT30S\",\"maxAttempts\":1}}");
        assertEquals(1, task.effectiveOptions().getRetry().getMaxAttempts());
        assertThrows(TypeSafeException.class, () -> task.run(runContextFactory.of()));
        server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void customConstantPolicyControlsActualPostAttempts() throws Exception {
        var task = task("{\"retry\":{\"type\":\"constant\",\"interval\":\"PT0.02S\",\"maxAttempts\":2}}");
        assertInstanceOf(Constant.class, task.effectiveOptions().getRetry());
        var failure = assertThrows(TypeSafeException.class, () -> task.run(runContextFactory.of()));
        assertEquals(529, failure.getStatusCode());
        server.verify(2, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void randomPolicyUsesConfiguredAttemptLimit() throws Exception {
        var task = task("{\"retry\":{\"type\":\"random\",\"minInterval\":\"PT0.01S\",\"maxInterval\":\"PT0.04S\",\"maxAttempts\":2}}");
        assertInstanceOf(io.kestra.core.models.tasks.retrys.Random.class, task.effectiveOptions().getRetry());
        assertThrows(TypeSafeException.class, () -> task.run(runContextFactory.of()));
        server.verify(2, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void oneAttemptDoesNotDisableApache429Retry() throws Exception {
        server.stubFor(post(urlEqualTo("/v1/systemone")).willReturn(aResponse().withStatus(429)));
        var task = task("{\"retry\":{\"type\":\"constant\",\"interval\":\"PT0.02S\",\"maxAttempts\":1}}");
        assertThrows(TypeSafeException.class, () -> task.run(runContextFactory.of()));
        server.verify(2, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void explicitStatusAndTransportOverridesArePreserved() throws Exception {
        var task = task("{\"retryOnStatusCodesByMethod\":{\"POST\":[]},\"retryableTransportFailureMethods\":[]}");
        assertEquals(List.of(), runContextFactory.of().render(task.effectiveOptions().getRetryableTransportFailureMethods()).asList(String.class));
        assertThrows(TypeSafeException.class, () -> task.run(runContextFactory.of()));
        server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void explicitlySuppliedTimeoutEqualToCoreDefaultIsPreserved() throws Exception {
        assertTimeouts(task("{\"timeout\":{\"connectTimeout\":\"PT11S\",\"readIdleTimeout\":\"PT5M\"}}").effectiveOptions(), 11, 300);
    }

    @Test
    void deprecatedExplicitTimeoutAliasesArePreserved() throws Exception {
        assertTimeouts(task("{\"connectTimeout\":\"PT6S\",\"readTimeout\":\"PT8S\"}").effectiveOptions(), 6, 8);
    }

    @Test
    void suppliedJavaConfigurationKeepsItsExactPolicy() {
        var supplied = HttpConfiguration.builder().build();
        var task = Evaluate.builder().options(supplied).build();
        assertSame(supplied.getRetry(), task.effectiveOptions().getRetry());
        assertEquals(1, task.effectiveOptions().getRetry().getMaxAttempts());
    }

    @Test
    void batchInheritsFieldPresenceAwareOptions() throws Exception {
        ObjectNode document = document("{\"timeout\":{\"connectTimeout\":\"PT7S\"}}");
        document.put("type", EvaluateBatch.class.getName());
        document.remove("state");
        document.putArray("from");
        var task = JacksonMapper.ofJson().treeToValue(document, EvaluateBatch.class);
        assertEquals(4, task.effectiveOptions().getRetry().getMaxAttempts());
        assertTimeouts(task.effectiveOptions(), 7, 120);
        assertEquals(0, task.run(runContextFactory.of()).getCount());
    }

    @Test
    void explicitNullRetryHasActionableValidationError() {
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class, () -> task("{\"retry\":null}"));
    }

    @Test
    void mixedTimeoutAliasesDoNotDependOnJsonFieldOrder() throws Exception {
        for (String options : List.of(
            "{\"connectTimeout\":\"PT6S\",\"timeout\":{\"readIdleTimeout\":\"PT8S\"}}",
            "{\"timeout\":{\"readIdleTimeout\":\"PT8S\"},\"connectTimeout\":\"PT6S\"}",
            "{\"readTimeout\":\"PT8S\",\"timeout\":{\"connectTimeout\":\"PT6S\"}}",
            "{\"timeout\":{\"connectTimeout\":\"PT6S\"},\"readTimeout\":\"PT8S\"}",
            "{\"timeout\":{\"connectTimeout\":\"PT6S\",\"readIdleTimeout\":\"PT8S\"},\"connectTimeout\":\"PT55S\"}",
            "{\"readTimeout\":\"PT55S\",\"timeout\":{\"connectTimeout\":\"PT6S\",\"readIdleTimeout\":\"PT8S\"}}"
        )) {
            assertTimeouts(task(options).effectiveOptions(), 6, 8);
        }
    }

    @Test
    void nullOptionsAndTimeoutUsePluginDefaults() throws Exception {
        for (String options : List.of("null", "{\"timeout\":null}")) {
            var config = task(options).effectiveOptions();
            assertEquals(4, config.getRetry().getMaxAttempts());
            assertTimeouts(config, 30, 120);
            assertEquals(List.of("POST"), runContextFactory.of().render(config.getRetryableTransportFailureMethods()).asList(String.class));
        }
    }

    @Test
    void oneAttemptPolicySurvivesWorkerSerialization() throws Exception {
        var original = task("{\"retry\":{\"type\":\"exponential\",\"interval\":\"PT1S\",\"maxInterval\":\"PT30S\",\"maxAttempts\":1},\"timeout\":{\"connectTimeout\":\"PT7S\"}}");
        var restored = roundTrip(original);
        assertEquals(1, restored.effectiveOptions().getRetry().getMaxAttempts());
        assertTimeouts(restored.effectiveOptions(), 7, 120);
        assertThrows(TypeSafeException.class, () -> restored.run(runContextFactory.of()));
        server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void emptyRetrySelectorsSurviveWorkerSerialization() throws Exception {
        var restored = roundTrip(task("{\"retryOnStatusCodesByMethod\":{},\"retryableTransportFailureMethods\":[]}"));
        assertEquals(List.of(), runContextFactory.of().render(restored.effectiveOptions().getRetryableTransportFailureMethods()).asList(String.class));
        assertEquals(java.util.Map.of(), runContextFactory.of().render(restored.effectiveOptions().getRetryOnStatusCodesByMethod()).asMap(String.class, List.class));
        assertThrows(TypeSafeException.class, () -> restored.run(runContextFactory.of()));
        server.verify(1, postRequestedFor(urlEqualTo("/v1/systemone")));
    }

    @Test
    void nullTransportSelectorKeepsItsMeaningAfterSerialization() throws Exception {
        var original = task("{\"retryableTransportFailureMethods\":null}");
        var context = runContextFactory.of();
        assertEquals(List.of(), context.render(original.effectiveOptions().getRetryableTransportFailureMethods()).asList(String.class));
        assertEquals(List.of(), context.render(roundTrip(original).effectiveOptions().getRetryableTransportFailureMethods()).asList(String.class));
    }

    @Test
    void otherHttpOptionsSurviveWorkerSerialization() throws Exception {
        var config = roundTrip(task("{\"followRedirects\":false,\"allowFailed\":true,\"retryOnStatusCodes\":[418]}")).effectiveOptions();
        var context = runContextFactory.of();
        assertEquals(false, context.render(config.getFollowRedirects()).as(Boolean.class).orElseThrow());
        assertEquals(true, context.render(config.getAllowFailed()).as(Boolean.class).orElseThrow());
        assertEquals(List.of(418), context.render(config.getRetryOnStatusCodes()).asList(Integer.class));
        assertEquals(4, config.getRetry().getMaxAttempts());
    }

    private Evaluate roundTrip(Evaluate original) throws Exception {
        return JacksonMapper.ofJson().readValue(JacksonMapper.ofJson().writeValueAsString(original), Evaluate.class);
    }

    private Evaluate task(String options) throws Exception {
        return JacksonMapper.ofJson().treeToValue(document(options), Evaluate.class);
    }

    private ObjectNode document(String options) throws Exception {
        ObjectNode document = JacksonMapper.ofJson().createObjectNode();
        document.put("id", "options");
        document.put("type", Evaluate.class.getName());
        document.put("baseUrl", server.baseUrl());
        document.put("state", "urgent");
        document.putObject("questions").putObject("urgent").put("type", "NOUL").put("instructions", "Is this urgent?");
        if (options != null) {
            document.set("options", JacksonMapper.ofJson().readTree(options));
        }
        return document;
    }

    private void assertTimeouts(HttpConfiguration config, long connect, long read) throws Exception {
        var context = runContextFactory.of();
        assertEquals(Duration.ofSeconds(connect), context.render(config.getTimeout().getConnectTimeout()).as(Duration.class).orElseThrow());
        assertEquals(Duration.ofSeconds(read), context.render(config.getTimeout().getReadIdleTimeout()).as(Duration.class).orElseThrow());
    }
}
