package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.servlet.NettyServletContext;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

import static java.util.Objects.requireNonNull;

public record NettyHandlerConfig(
        Executor workerExecutor,
        boolean secure,
        List<Filter> servletFilters,
        Optional<Servlet> fallbackServlet,
        ServletContext servletContext,
        ProcessForwardedMode processForwarded,
        boolean showStackTrace,
        boolean legacyUriCompliance,
        boolean requestCancellationEnabled,
        int maxResponseHeaderSize,
        int outputBufferSize,
        NettyResponseCompressor compressor,
        NettyRequestLogger requestLogger)
{
    public NettyHandlerConfig
    {
        requireNonNull(workerExecutor, "workerExecutor is null");
        servletFilters = List.copyOf(requireNonNull(servletFilters, "servletFilters is null"));
        requireNonNull(fallbackServlet, "fallbackServlet is null");
        servletContext = servletContext != null ? servletContext : NettyServletContext.create("netty");
        requireNonNull(processForwarded, "processForwarded is null");
        outputBufferSize = outputBufferSize > 0 ? outputBufferSize : 32 * 1024;
    }
}
