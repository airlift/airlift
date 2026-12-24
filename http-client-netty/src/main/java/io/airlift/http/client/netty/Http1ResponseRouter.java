package io.airlift.http.client.netty;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;

/**
 * Reusable HTTP/1.1 response handler installed once per pooled channel, routing inbound events
 * to the currently attached request attempt without mutating the pipeline per request.
 */
final class Http1ResponseRouter
        extends ChannelInboundHandlerAdapter
{
    interface Http1ResponseListener
    {
        void onMessage(Object msg);

        void onChannelInactive();

        void onExceptionCaught(Throwable cause);
    }

    private volatile Http1ResponseListener activeListener;

    void attach(Http1ResponseListener listener)
    {
        this.activeListener = listener;
    }

    void detach(Http1ResponseListener listener)
    {
        if (this.activeListener == listener) {
            this.activeListener = null;
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg)
    {
        Http1ResponseListener listener = this.activeListener;
        if (listener != null) {
            listener.onMessage(msg);
            return;
        }
        ReferenceCountUtil.release(msg);
        if (Boolean.TRUE.equals(ctx.channel().attr(NettyConnectionPool.IN_POOL).get())) {
            ctx.close();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx)
            throws Exception
    {
        Http1ResponseListener listener = this.activeListener;
        if (listener != null) {
            listener.onChannelInactive();
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
    {
        Http1ResponseListener listener = this.activeListener;
        if (listener != null) {
            listener.onExceptionCaught(cause);
            return;
        }
        ctx.close();
    }
}
