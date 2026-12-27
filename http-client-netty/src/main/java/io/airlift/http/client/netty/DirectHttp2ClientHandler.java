package io.airlift.http.client.netty;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http2.AbstractHttp2ConnectionHandlerBuilder;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2EventAdapter;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameListener;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.util.collection.IntObjectHashMap;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Direct connection-level HTTP/2 client handler that dispatches streams via an event-loop-confined
 * {@link IntObjectHashMap} without allocating per-request {@code Http2StreamChannel}s or child pipelines.
 */
final class DirectHttp2ClientHandler
        extends Http2ConnectionHandler
{
    private static final int DEFAULT_INITIAL_WINDOW_SIZE = 65535;

    interface StreamListener
    {
        void onHeaders(Http2Headers headers, boolean endStream);

        void onData(ByteBuf data, boolean endStream);

        void onReset(long errorCode);

        void onChannelClosed(Throwable cause);

        boolean isReadPaused();

        default void onWritabilityChanged(boolean writable) {}
    }

    private final IntObjectHashMap<StreamListener> streams = new IntObjectHashMap<>();
    private final IntObjectHashMap<Integer> pausedUnconsumedBytes = new IntObjectHashMap<>();
    private final int initialSessionWindowSize;
    private volatile IntConsumer remoteMaxStreamsListener;
    private volatile Runnable goAwayListener;
    private volatile ChannelHandlerContext handlerCtx;
    private boolean sessionWindowApplied;

    private DirectHttp2ClientHandler(
            Http2ConnectionDecoder decoder,
            Http2ConnectionEncoder encoder,
            Http2Settings initialSettings,
            int initialSessionWindowSize)
    {
        super(decoder, encoder, initialSettings);
        this.initialSessionWindowSize = initialSessionWindowSize;
    }

    static DirectHttp2ClientHandler create(Http2Settings settings, int initialSessionWindowSize)
    {
        return new Builder(settings, initialSessionWindowSize).build();
    }

    void setConnectionListeners(IntConsumer remoteMaxStreamsListener, Runnable goAwayListener)
    {
        this.remoteMaxStreamsListener = remoteMaxStreamsListener;
        this.goAwayListener = goAwayListener;
        // Also deliver current remote max streams if SETTINGS already arrived before listeners were attached
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx != null && ctx.executor().inEventLoop()) {
            int maxStreams = connection().local().maxActiveStreams();
            if (maxStreams > 0 && remoteMaxStreamsListener != null) {
                remoteMaxStreamsListener.accept(maxStreams);
            }
        }
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx)
            throws Exception
    {
        this.handlerCtx = ctx;
        super.handlerAdded(ctx);
        if (ctx.channel().isActive()) {
            applySessionReceiveWindow(ctx);
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx)
            throws Exception
    {
        this.handlerCtx = ctx;
        super.channelActive(ctx);
        applySessionReceiveWindow(ctx);
    }

    private void applySessionReceiveWindow(ChannelHandlerContext ctx)
    {
        if (sessionWindowApplied) {
            return;
        }
        sessionWindowApplied = true;
        int delta = initialSessionWindowSize - DEFAULT_INITIAL_WINDOW_SIZE;
        if (delta > 0) {
            try {
                decoder().flowController().incrementWindowSize(connection().connectionStream(), delta);
                ctx.flush();
            }
            catch (Http2Exception e) {
                onError(ctx, false, e);
            }
        }
    }

    /**
     * Opens a new HTTP/2 stream and writes HEADERS. Must be called on the channel's event loop.
     */
    private void flushHttp2(ChannelHandlerContext ctx)
    {
        flush(ctx);
    }

    int openStream(Http2Headers headers, boolean endStream, StreamListener listener, ChannelPromise promise)
    {
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx == null || !ctx.channel().isActive()) {
            promise.tryFailure(new IOException("HTTP/2 connection is not active"));
            return -1;
        }
        int streamId = connection().local().incrementAndGetNextStreamId();
        if (streamId <= 0) {
            promise.tryFailure(new IOException("HTTP/2 stream ID space exhausted"));
            return -1;
        }
        streams.put(streamId, listener);
        encoder().writeHeaders(ctx, streamId, headers, 0, endStream, promise);
        if (endStream) {
            flushHttp2(ctx);
        }
        return streamId;
    }

    /**
     * Writes DATA for an open stream. Must be called on the channel's event loop.
     */
    void writeData(int streamId, ByteBuf data, boolean endStream, ChannelPromise promise)
    {
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx == null || !ctx.channel().isActive()) {
            data.release();
            promise.tryFailure(new IOException("HTTP/2 connection is not active"));
            return;
        }
        encoder().writeData(ctx, streamId, data, 0, endStream, promise);
        flushHttp2(ctx);
        notifyStreamWritability(ctx, streamId);
    }

    /**
     * Checks whether the given HTTP/2 stream is currently writable according to both channel
     * and HTTP/2 flow-control state. Must be called on the channel's event loop.
     */
    boolean isStreamWritable(int streamId)
    {
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx == null || !ctx.channel().isActive() || !ctx.channel().isWritable()) {
            return false;
        }
        Http2Stream stream = connection().stream(streamId);
        return stream != null && encoder().flowController().isWritable(stream);
    }

    int remoteInitialWindowSize()
    {
        return connection().remote().flowController().initialWindowSize();
    }

    void flushConnection()
    {
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx != null && ctx.channel().isActive()) {
            flushHttp2(ctx);
        }
    }

    void resetStream(int streamId, long errorCode)
    {
        streams.remove(streamId);
        pausedUnconsumedBytes.remove(streamId);
        ChannelHandlerContext ctx = this.handlerCtx;
        if (ctx != null && ctx.channel().isActive() && connection().stream(streamId) != null) {
            encoder().writeRstStream(ctx, streamId, errorCode, ctx.newPromise());
            flushHttp2(ctx);
        }
    }

    void resumeStream(int streamId)
    {
        Integer held = pausedUnconsumedBytes.remove(streamId);
        ChannelHandlerContext ctx = this.handlerCtx;
        if (held != null && held > 0 && ctx != null && ctx.channel().isActive()) {
            Http2Stream stream = connection().stream(streamId);
            if (stream != null) {
                try {
                    decoder().flowController().consumeBytes(stream, held);
                    flushHttp2(ctx);
                }
                catch (Http2Exception ignored) {
                }
            }
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx)
            throws Exception
    {
        notifyAllStreamWritability(ctx);
        super.channelWritabilityChanged(ctx);
    }

    private void notifyAllStreamWritability(ChannelHandlerContext ctx)
    {
        if (streams.isEmpty()) {
            return;
        }
        boolean channelWritable = ctx.channel().isWritable();
        for (IntObjectHashMap.PrimitiveEntry<StreamListener> entry : streams.entries()) {
            Http2Stream stream = connection().stream(entry.key());
            boolean writable = channelWritable && stream != null && encoder().flowController().isWritable(stream);
            entry.value().onWritabilityChanged(writable);
        }
    }

    private void notifyStreamWritability(ChannelHandlerContext ctx, int streamId)
    {
        if (streamId == 0) {
            notifyAllStreamWritability(ctx);
            return;
        }
        StreamListener listener = streams.get(streamId);
        if (listener == null) {
            return;
        }
        Http2Stream stream = connection().stream(streamId);
        boolean writable = ctx.channel().isWritable() && stream != null && encoder().flowController().isWritable(stream);
        listener.onWritabilityChanged(writable);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx)
            throws Exception
    {
        failAllStreams(new EOFException("HTTP/2 connection closed before end of response"));
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
            throws Exception
    {
        failAllStreams(cause);
        super.exceptionCaught(ctx, cause);
    }

    private void failAllStreams(Throwable cause)
    {
        if (streams.isEmpty()) {
            pausedUnconsumedBytes.clear();
            return;
        }
        List<StreamListener> active = new ArrayList<>(streams.values());
        streams.clear();
        pausedUnconsumedBytes.clear();
        for (StreamListener listener : active) {
            listener.onChannelClosed(cause);
        }
    }

    private Http2FrameListener createFrameListener()
    {
        return new Http2EventAdapter()
        {
            @Override
            public void onHeadersRead(
                    ChannelHandlerContext ctx,
                    int streamId,
                    Http2Headers headers,
                    int streamDependency,
                    short weight,
                    boolean exclusive,
                    int padding,
                    boolean endOfStream)
            {
                handleHeaders(streamId, headers, endOfStream);
            }

            @Override
            public void onHeadersRead(
                    ChannelHandlerContext ctx,
                    int streamId,
                    Http2Headers headers,
                    int padding,
                    boolean endOfStream)
            {
                handleHeaders(streamId, headers, endOfStream);
            }

            private void handleHeaders(int streamId, Http2Headers headers, boolean endOfStream)
            {
                StreamListener listener = endOfStream ? streams.remove(streamId) : streams.get(streamId);
                if (endOfStream) {
                    pausedUnconsumedBytes.remove(streamId);
                }
                if (listener != null) {
                    listener.onHeaders(headers, endOfStream);
                }
            }

            @Override
            public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding, boolean endOfStream)
            {
                int processed = data.readableBytes() + padding;
                StreamListener listener = endOfStream ? streams.remove(streamId) : streams.get(streamId);
                if (listener != null) {
                    listener.onData(data, endOfStream);
                }
                if (endOfStream) {
                    pausedUnconsumedBytes.remove(streamId);
                    return processed;
                }
                if (listener != null && listener.isReadPaused()) {
                    Integer prev = pausedUnconsumedBytes.get(streamId);
                    pausedUnconsumedBytes.put(streamId, Integer.valueOf((prev == null ? 0 : prev) + processed));
                    return 0;
                }
                return processed;
            }

            @Override
            public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode)
            {
                pausedUnconsumedBytes.remove(streamId);
                StreamListener listener = streams.remove(streamId);
                if (listener != null) {
                    listener.onReset(errorCode);
                }
            }

            @Override
            public void onWindowUpdateRead(ChannelHandlerContext ctx, int streamId, int windowSizeIncrement)
            {
                notifyStreamWritability(ctx, streamId);
            }

            @Override
            public void onSettingsRead(ChannelHandlerContext ctx, Http2Settings settings)
            {
                Long maxStreams = settings.maxConcurrentStreams();
                if (maxStreams != null) {
                    IntConsumer listener = remoteMaxStreamsListener;
                    if (listener != null) {
                        listener.accept((int) Math.min(Integer.MAX_VALUE, Math.max(1L, maxStreams)));
                    }
                }
            }

            @Override
            public void onGoAwayRead(ChannelHandlerContext ctx, int lastStreamId, long errorCode, ByteBuf debugData)
            {
                Runnable listener = goAwayListener;
                if (listener != null) {
                    listener.run();
                }
                // Fail streams with ID > lastStreamId that the peer refused to process
                if (!streams.isEmpty()) {
                    List<Integer> rejectedIds = new ArrayList<>();
                    for (IntObjectHashMap.PrimitiveEntry<StreamListener> entry : streams.entries()) {
                        if (entry.key() > lastStreamId) {
                            rejectedIds.add(entry.key());
                        }
                    }
                    for (int id : rejectedIds) {
                        pausedUnconsumedBytes.remove(id);
                        StreamListener listenerObj = streams.remove(id);
                        if (listenerObj != null) {
                            listenerObj.onReset(errorCode != Http2Error.NO_ERROR.code() ? errorCode : Http2Error.REFUSED_STREAM.code());
                        }
                    }
                }
            }
        };
    }

    private static final class Builder
            extends AbstractHttp2ConnectionHandlerBuilder<DirectHttp2ClientHandler, Builder>
    {
        private final int initialSessionWindowSize;

        private Builder(Http2Settings settings, int initialSessionWindowSize)
        {
            this.initialSessionWindowSize = initialSessionWindowSize;
            connection(new DefaultHttp2Connection(false));
            initialSettings(settings);
        }

        @Override
        protected DirectHttp2ClientHandler build(
                Http2ConnectionDecoder decoder,
                Http2ConnectionEncoder encoder,
                Http2Settings initialSettings)
        {
            return new DirectHttp2ClientHandler(decoder, encoder, initialSettings, initialSessionWindowSize);
        }

        @Override
        public DirectHttp2ClientHandler build()
        {
            // Install a delegating listener that forwards to the constructed handler's listener
            final DirectHttp2ClientHandler[] holder = new DirectHttp2ClientHandler[1];
            frameListener(new Http2EventAdapter()
            {
                private Http2FrameListener delegate;

                private Http2FrameListener delegate()
                {
                    if (delegate == null) {
                        delegate = holder[0].createFrameListener();
                    }
                    return delegate;
                }

                @Override
                public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int streamDependency, short weight, boolean exclusive, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    delegate().onHeadersRead(ctx, streamId, headers, streamDependency, weight, exclusive, padding, endOfStream);
                }

                @Override
                public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    delegate().onHeadersRead(ctx, streamId, headers, padding, endOfStream);
                }

                @Override
                public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    return delegate().onDataRead(ctx, streamId, data, padding, endOfStream);
                }

                @Override
                public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode)
                        throws Http2Exception
                {
                    delegate().onRstStreamRead(ctx, streamId, errorCode);
                }

                @Override
                public void onWindowUpdateRead(ChannelHandlerContext ctx, int streamId, int windowSizeIncrement)
                        throws Http2Exception
                {
                    delegate().onWindowUpdateRead(ctx, streamId, windowSizeIncrement);
                }

                @Override
                public void onSettingsRead(ChannelHandlerContext ctx, Http2Settings settings)
                        throws Http2Exception
                {
                    delegate().onSettingsRead(ctx, settings);
                }

                @Override
                public void onGoAwayRead(ChannelHandlerContext ctx, int lastStreamId, long errorCode, ByteBuf debugData)
                        throws Http2Exception
                {
                    delegate().onGoAwayRead(ctx, lastStreamId, errorCode, debugData);
                }
            });
            DirectHttp2ClientHandler handler = super.build();
            holder[0] = handler;
            return handler;
        }
    }
}
