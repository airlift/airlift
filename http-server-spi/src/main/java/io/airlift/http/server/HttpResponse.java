package io.airlift.http.server;

import jakarta.annotation.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.util.Collection;

public interface HttpResponse
{
    int getStatus();

    void setStatus(int status);

    @Nullable
    String getHeader(String name);

    Collection<String> getHeaders(String name);

    Collection<String> getHeaderNames();

    void setHeader(String name, @Nullable String value);

    void addHeader(String name, String value);

    @Nullable
    String getContentType();

    void setContentType(@Nullable String contentType);

    void setCharacterEncoding(String encoding);

    default void setCharacterEncoding(Charset charset)
    {
        setCharacterEncoding(charset.name());
    }

    OutputStream getOutputStream()
            throws IOException;

    PrintWriter getWriter()
            throws IOException;

    void sendError(int status)
            throws IOException;

    void sendError(int status, @Nullable String message)
            throws IOException;

    void flushBuffer()
            throws IOException;

    boolean isCommitted();
}
