package io.airlift.http.server.netty.servlet;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

import java.io.IOException;
import java.util.List;

import static java.util.Objects.requireNonNull;

public final class NettyFilterChain
        implements FilterChain
{
    @FunctionalInterface
    public interface TerminalHandler
    {
        void handle(ServletRequest request, ServletResponse response)
                throws IOException, ServletException;
    }

    private final List<Filter> filters;
    private final TerminalHandler terminalHandler;
    private int index;

    public NettyFilterChain(List<Filter> filters, TerminalHandler terminalHandler)
    {
        this.filters = requireNonNull(filters, "filters is null");
        this.terminalHandler = requireNonNull(terminalHandler, "terminalHandler is null");
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response)
            throws IOException, ServletException
    {
        if (index < filters.size()) {
            Filter next = filters.get(index++);
            next.doFilter(request, response, this);
        }
        else {
            terminalHandler.handle(request, response);
        }
    }
}
