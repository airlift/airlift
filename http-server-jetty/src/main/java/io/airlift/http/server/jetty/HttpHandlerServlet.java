package io.airlift.http.server.jetty;

import io.airlift.http.server.HttpHandler;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import static java.util.Objects.requireNonNull;

final class HttpHandlerServlet
        extends HttpServlet
{
    private final HttpHandler handler;

    HttpHandlerServlet(HttpHandler handler)
    {
        this.handler = requireNonNull(handler, "handler is null");
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp)
            throws IOException
    {
        handler.handle(new JettyHttpRequest(req), new JettyHttpResponse(resp));
    }
}
