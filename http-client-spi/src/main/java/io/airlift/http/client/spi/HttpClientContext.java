package io.airlift.http.client.spi;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Injector;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpRequestFilter;
import io.airlift.http.client.HttpStatusListener;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;

import java.lang.annotation.Annotation;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public record HttpClientContext(
        String name,
        HttpClientConfig config,
        List<HttpRequestFilter> filters,
        OpenTelemetry openTelemetry,
        Tracer tracer,
        Optional<String> environment,
        Set<HttpStatusListener> httpStatusListeners,
        Optional<Injector> injector,
        Optional<Class<? extends Annotation>> annotation)
{
    public HttpClientContext
    {
        requireNonNull(name, "name is null");
        requireNonNull(config, "config is null");
        filters = ImmutableList.copyOf(requireNonNull(filters, "filters is null"));
        requireNonNull(openTelemetry, "openTelemetry is null");
        requireNonNull(tracer, "tracer is null");
        requireNonNull(environment, "environment is null");
        httpStatusListeners = ImmutableSet.copyOf(requireNonNull(httpStatusListeners, "httpStatusListeners is null"));
        requireNonNull(injector, "injector is null");
        requireNonNull(annotation, "annotation is null");
    }
}
