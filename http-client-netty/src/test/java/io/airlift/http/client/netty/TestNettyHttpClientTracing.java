package io.airlift.http.client.netty;

import com.google.common.collect.ImmutableList;
import io.airlift.http.client.AbstractHttpClientTestTracing;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;

import java.util.Optional;

public class TestNettyHttpClientTracing
        extends AbstractHttpClientTestTracing
{
    @Override
    protected HttpClient createClient(String name, HttpClientConfig config)
    {
        return new NettyHttpClient(name, config);
    }

    @Override
    protected HttpClient createClient(String name, HttpClientConfig config, OpenTelemetry openTelemetry, Tracer tracer)
    {
        return new NettyHttpClient(
                name,
                config,
                ImmutableList.of(),
                openTelemetry,
                tracer,
                Optional.empty(),
                Optional.empty());
    }
}
