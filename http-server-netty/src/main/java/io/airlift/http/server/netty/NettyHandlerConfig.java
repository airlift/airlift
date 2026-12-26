package io.airlift.http.server.netty;

import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

import static java.util.Objects.requireNonNull;

public record NettyHandlerConfig(
        Executor workerExecutor,
        boolean secure,
        List<HttpFilter> filters,
        Optional<HttpHandler> fallbackHandler,
        ProcessForwardedMode processForwarded,
        boolean showStackTrace,
        boolean legacyUriCompliance,
        boolean requestCancellationEnabled,
        int maxResponseHeaderSize,
        int outputBufferSize,
        NettyResponseCompressor compressor,
        HttpRequestLog requestLogger,
        NettyConnectionStats connectionStats)
{
    public NettyHandlerConfig
    {
        requireNonNull(workerExecutor, "workerExecutor is null");
        filters = List.copyOf(requireNonNull(filters, "filters is null"));
        requireNonNull(fallbackHandler, "fallbackHandler is null");
        requireNonNull(processForwarded, "processForwarded is null");
        outputBufferSize = outputBufferSize > 0 ? outputBufferSize : 32 * 1024;
    }
}
