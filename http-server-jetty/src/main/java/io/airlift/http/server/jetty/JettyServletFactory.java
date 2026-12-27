package io.airlift.http.server.jetty;

import jakarta.servlet.Servlet;

/**
 * Internal SPI implemented by JAX-RS Jersey integration to supply the root {@link Servlet}
 * mounted inside {@link JettyHttpServer}.
 */
@FunctionalInterface
public interface JettyServletFactory
{
    Servlet createServlet();
}
