package io.airlift.http.server;

import jakarta.annotation.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.util.Collection;

import static java.util.Objects.requireNonNull;

public class HttpResponseWrapper
        implements HttpResponse
{
    private final HttpResponse delegate;

    public HttpResponseWrapper(HttpResponse delegate)
    {
        this.delegate = requireNonNull(delegate, "delegate is null");
    }

    public HttpResponse getResponse()
    {
        return delegate;
    }

    @Override
    public int getStatus()
    {
        return delegate.getStatus();
    }

    @Override
    public void setStatus(int status)
    {
        delegate.setStatus(status);
    }

    @Override
    @Nullable
    public String getHeader(String name)
    {
        return delegate.getHeader(name);
    }

    @Override
    public Collection<String> getHeaders(String name)
    {
        return delegate.getHeaders(name);
    }

    @Override
    public Collection<String> getHeaderNames()
    {
        return delegate.getHeaderNames();
    }

    @Override
    public void setHeader(String name, String value)
    {
        delegate.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value)
    {
        delegate.addHeader(name, value);
    }

    @Override
    @Nullable
    public String getContentType()
    {
        return delegate.getContentType();
    }

    @Override
    public void setContentType(@Nullable String contentType)
    {
        delegate.setContentType(contentType);
    }

    @Override
    public void setCharacterEncoding(String encoding)
    {
        delegate.setCharacterEncoding(encoding);
    }

    @Override
    public OutputStream getOutputStream()
            throws IOException
    {
        return delegate.getOutputStream();
    }

    @Override
    public PrintWriter getWriter()
            throws IOException
    {
        return delegate.getWriter();
    }

    @Override
    public void sendError(int status)
            throws IOException
    {
        delegate.sendError(status);
    }

    @Override
    public void sendError(int status, @Nullable String message)
            throws IOException
    {
        delegate.sendError(status, message);
    }

    @Override
    public void flushBuffer()
            throws IOException
    {
        delegate.flushBuffer();
    }

    @Override
    public boolean isCommitted()
    {
        return delegate.isCommitted();
    }
}
