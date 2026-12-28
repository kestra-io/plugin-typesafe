package io.kestra.plugin.typesafe;

import java.io.IOException;
import java.util.List;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;

/**
 * Applies TypeSafe defaults before field-presence information is lost in core's
 * builder. In particular, an explicit one-attempt retry must never be treated as
 * an omitted retry just because it equals core's default. This configures values
 * only; it does not implement or decorate a retry policy.
 */
public class TypeSafeHttpConfigurationDeserializer extends JsonDeserializer<HttpConfiguration> {
    @Override
    public HttpConfiguration deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonNode input = parser.getCodec().readTree(parser);
        if (!input.isObject()) {
            throw JsonMappingException.from(parser, "TypeSafe 'options' must be an object.");
        }
        if (input.has("retry") && input.get("retry").isNull()) {
            throw JsonMappingException.from(parser, "Use options.retry.maxAttempts: 1 to disable core retries; retry must not be null.");
        }
        // Core's alias setters and timeout setter otherwise overwrite each other
        // according to JSON key order. Canonical nested fields take precedence.
        ObjectNode normalized = input.deepCopy();
        JsonNode suppliedTimeout = normalized.path("timeout");
        if (!suppliedTimeout.isMissingNode() && !suppliedTimeout.isNull() && !suppliedTimeout.isObject()) {
            throw JsonMappingException.from(parser, "TypeSafe 'options.timeout' must be an object.");
        }
        ObjectNode timeoutFields = suppliedTimeout.isObject() ? (ObjectNode) suppliedTimeout : normalized.putObject("timeout");
        if (!timeoutFields.hasNonNull("connectTimeout") && normalized.hasNonNull("connectTimeout")) {
            timeoutFields.set("connectTimeout", normalized.get("connectTimeout"));
        }
        if (!timeoutFields.hasNonNull("readIdleTimeout") && normalized.hasNonNull("readTimeout")) {
            timeoutFields.set("readIdleTimeout", normalized.get("readTimeout"));
        }
        normalized.remove("connectTimeout");
        normalized.remove("readTimeout");
        var defaults = AbstractTypeSafe.defaultOptions();
        var options = parser.getCodec().treeToValue(normalized, HttpConfiguration.class);
        var builder = options.toBuilder();
        if (!input.has("retry")) {
            builder.retry(defaults.getRetry());
        }
        if (!input.has("retryOnStatusCodesByMethod")) {
            builder.retryOnStatusCodesByMethod(defaults.getRetryOnStatusCodesByMethod());
        }
        if (!input.has("retryableTransportFailureMethods")) {
            builder.retryableTransportFailureMethods(defaults.getRetryableTransportFailureMethods());
        } else if (input.get("retryableTransportFailureMethods").isNull()) {
            // Core renders null as an empty list. Materialize it so NON_NULL
            // serialization cannot omit it and re-enable defaults on the worker.
            builder.retryableTransportFailureMethods(Property.ofValue(List.of()));
        }
        var timeout = options.getTimeout() == null ? defaults.getTimeout().toBuilder() : options.getTimeout().toBuilder();
        if (!timeoutFields.hasNonNull("connectTimeout")) {
            timeout.connectTimeout(defaults.getTimeout().getConnectTimeout());
        }
        if (!timeoutFields.hasNonNull("readIdleTimeout")) {
            timeout.readIdleTimeout(defaults.getTimeout().getReadIdleTimeout());
        }
        return builder.timeout(timeout.build()).build();
    }
}
