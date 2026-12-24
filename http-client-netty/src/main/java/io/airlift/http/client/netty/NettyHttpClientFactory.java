package io.airlift.http.client.netty;

import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.spi.HttpClientContext;
import io.airlift.http.client.spi.HttpClientFactory;
import io.netty.handler.ssl.SslContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.airlift.http.client.spi.GuiceBindingLookup.findOptionalBinding;

public class NettyHttpClientFactory
        implements HttpClientFactory
{
    public static final String NAME = "netty";
    private static final HttpClientConfig DEFAULTS = new HttpClientConfig();

    @Override
    public String getName()
    {
        return NAME;
    }

    @Override
    public HttpClient create(HttpClientContext context)
    {
        validateSupportedConfig(context.config());
        Optional<SslContext> sslContext = findOptionalBinding(
                context.injector(),
                context.annotation(),
                SslContext.class);
        return new NettyHttpClient(
                context.name(),
                context.config(),
                context.filters(),
                context.openTelemetry(),
                context.tracer(),
                context.environment(),
                sslContext,
                context.httpStatusListeners());
    }

    static void validateSupportedConfig(HttpClientConfig config)
    {
        List<String> unsupported = new ArrayList<>();
        if (!Objects.equals(config.getDestinationIdleTimeout(), DEFAULTS.getDestinationIdleTimeout())) {
            unsupported.add("http-client.destination-idle-timeout");
        }
        if (!Objects.equals(config.getRequestBufferSize(), DEFAULTS.getRequestBufferSize())) {
            unsupported.add("http-client.request-buffer-size");
        }
        if (!Objects.equals(config.getMaxRequestHeaderSize(), DEFAULTS.getMaxRequestHeaderSize())) {
            unsupported.add("http-client.max-request-header-size");
        }
        if (!Objects.equals(config.getMaxHeapMemory(), DEFAULTS.getMaxHeapMemory())) {
            unsupported.add("http-client.max-heap-memory");
        }
        if (!Objects.equals(config.getMaxDirectMemory(), DEFAULTS.getMaxDirectMemory())) {
            unsupported.add("http-client.max-direct-memory");
        }
        if (config.getHttp2ConnectionStripes() != DEFAULTS.getHttp2ConnectionStripes()) {
            unsupported.add("http-client.http2.connection-stripes");
        }
        if (config.getRecordRequestComplete() != DEFAULTS.getRecordRequestComplete()) {
            unsupported.add("http-client.record-request-complete");
        }
        if (config.isConnectBlocking() != DEFAULTS.isConnectBlocking()) {
            unsupported.add("http-client.connect-blocking");
        }
        if (config.getTimeoutThreads() != DEFAULTS.getTimeoutThreads()) {
            unsupported.add("http-client.timeout-threads");
        }
        if (config.getTimeoutConcurrency() != DEFAULTS.getTimeoutConcurrency()) {
            unsupported.add("http-client.timeout-concurrency");
        }
        if (config.isStrictEventOrdering() != DEFAULTS.isStrictEventOrdering()) {
            unsupported.add("http-client.strict-event-ordering");
        }
        if (config.isTrackMemoryAllocations() != DEFAULTS.isTrackMemoryAllocations()) {
            unsupported.add("http-client.track-memory-allocations");
        }
        if (!unsupported.isEmpty()) {
            throw new IllegalArgumentException(
                    "Unsupported HttpClientConfig properties for Netty HTTP client: " + unsupported);
        }
    }
}
