package io.airlift.http.server.spi;

public interface HttpServerFactory
{
    String getName();

    HttpServerInstance create(HttpServerContext context);
}
