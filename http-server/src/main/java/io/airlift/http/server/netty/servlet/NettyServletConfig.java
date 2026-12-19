package io.airlift.http.server.netty.servlet;

import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;

import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

import static java.util.Objects.requireNonNull;

public final class NettyServletConfig
        implements FilterConfig, ServletConfig
{
    private final String name;
    private final ServletContext servletContext;

    public NettyServletConfig(String name)
    {
        this(name, NettyServletContext.create(name));
    }

    public NettyServletConfig(String name, ServletContext servletContext)
    {
        this.name = requireNonNull(name, "name is null");
        this.servletContext = requireNonNull(servletContext, "servletContext is null");
    }

    @Override
    public String getFilterName()
    {
        return name;
    }

    @Override
    public String getServletName()
    {
        return name;
    }

    @Override
    public ServletContext getServletContext()
    {
        return servletContext;
    }

    @Override
    public String getInitParameter(String name)
    {
        return null;
    }

    @Override
    public Enumeration<String> getInitParameterNames()
    {
        return Collections.enumeration(List.of());
    }
}
