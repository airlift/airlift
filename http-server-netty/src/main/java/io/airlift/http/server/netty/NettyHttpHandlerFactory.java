package io.airlift.http.server.netty;

@FunctionalInterface
public interface NettyHttpHandlerFactory
{
    NettyRequestChannelHandler create(NettyHandlerConfig config);
}
