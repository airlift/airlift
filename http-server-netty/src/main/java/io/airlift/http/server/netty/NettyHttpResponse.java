package io.airlift.http.server.netty;

import io.airlift.http.server.HttpResponse;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import jakarta.annotation.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.function.Consumer;

public final class NettyHttpResponse
        implements HttpResponse
{
    private static final DefaultHttpHeadersFactory HEADERS_FACTORY = DefaultHttpHeadersFactory.headersFactory();

    private final ChannelHandlerContext ctx;
    private final Http2ResponseWriter h2Writer;
    private final HttpVersion protocolVersion;
    private boolean keepAlive;
    private final boolean http2;
    private final boolean headRequest;
    private final int outputBufferSize;
    @Nullable
    private final NettyResponseCompressor compressor;
    @Nullable
    private final String acceptEncoding;
    private final HttpHeaders headers = HEADERS_FACTORY.newHeaders();
    private final ByteBuf buffer;
    private final OutputStream rawOutputStream;
    private OutputStream outputStream;
    private OutputStream compressingStream;
    private boolean finishingStream;
    private PrintWriter writer;
    private int status = 200;
    private Charset charset = StandardCharsets.UTF_8;
    private boolean modified;
    private boolean statusOrBodyModified;
    private boolean committed;
    private boolean streaming;
    private boolean streamFinished;
    private long streamedBytes;
    private boolean released;
    private boolean flushingWriter;
    private boolean suppressStreamFlush;

    public NettyHttpResponse(
            ChannelHandlerContext ctx,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            int outputBufferSize)
    {
        this(ctx, null, protocolVersion, keepAlive, http2, headRequest, outputBufferSize, null, null);
    }

    public NettyHttpResponse(
            ChannelHandlerContext ctx,
            @Nullable Http2ResponseWriter h2Writer,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            int outputBufferSize)
    {
        this(ctx, h2Writer, protocolVersion, keepAlive, http2, headRequest, outputBufferSize, null, null);
    }

    public NettyHttpResponse(
            ChannelHandlerContext ctx,
            @Nullable Http2ResponseWriter h2Writer,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            int outputBufferSize,
            @Nullable NettyResponseCompressor compressor,
            @Nullable String acceptEncoding)
    {
        this.ctx = ctx;
        this.h2Writer = h2Writer;
        this.protocolVersion = protocolVersion;
        this.keepAlive = keepAlive;
        this.http2 = http2;
        this.headRequest = headRequest;
        this.outputBufferSize = outputBufferSize > 0 ? outputBufferSize : 32 * 1024;
        this.compressor = compressor;
        this.acceptEncoding = acceptEncoding;
        this.buffer = ctx.alloc().buffer(Math.min(4096, this.outputBufferSize));
        this.rawOutputStream = new ResponseOutputStream();
        this.outputStream = new DelegatingOutputStream();
    }

    @Override
    public int getStatus()
    {
        return status;
    }

    @Override
    public void setStatus(int status)
    {
        if (!committed) {
            this.status = status;
            this.modified = true;
            this.statusOrBodyModified = true;
        }
    }

    public boolean containsHeader(String name)
    {
        return headers.contains(name);
    }

    public boolean isModified()
    {
        return modified || committed || streaming || buffer.readableBytes() > 0;
    }

    public boolean isStatusOrBodyModified()
    {
        return statusOrBodyModified || committed || streaming || buffer.readableBytes() > 0;
    }

    @Override
    public String getHeader(String name)
    {
        return headers.get(name);
    }

    @Override
    public Collection<String> getHeaders(String name)
    {
        return headers.getAll(name);
    }

    @Override
    public Collection<String> getHeaderNames()
    {
        return headers.names();
    }

    @Override
    public void setHeader(String name, @Nullable String value)
    {
        if (!committed) {
            if (value == null) {
                headers.remove(name);
            }
            else {
                headers.set(name, value);
            }
            modified = true;
        }
    }

    @Override
    public void addHeader(String name, String value)
    {
        if (!committed && value != null) {
            headers.add(name, value);
            modified = true;
        }
    }

    @Override
    public String getContentType()
    {
        return headers.get(HttpHeaderNames.CONTENT_TYPE);
    }

    @Override
    public void setContentType(@Nullable String contentType)
    {
        if (!committed) {
            if (contentType == null) {
                headers.remove(HttpHeaderNames.CONTENT_TYPE);
            }
            else {
                headers.set(HttpHeaderNames.CONTENT_TYPE, contentType);
            }
            modified = true;
        }
    }

    @Override
    public void setCharacterEncoding(String encoding)
    {
        if (!committed && encoding != null) {
            this.charset = Charset.forName(encoding);
        }
    }

    @Override
    public OutputStream getOutputStream()
    {
        return outputStream;
    }

    @Override
    public PrintWriter getWriter()
    {
        if (writer == null) {
            writer = new PrintWriter(new OutputStreamWriter(outputStream, charset), false);
        }
        return writer;
    }

    @Override
    public void sendError(int status)
            throws IOException
    {
        sendError(status, null);
    }

    @Override
    public void sendError(int status, @Nullable String message)
            throws IOException
    {
        if (committed) {
            return;
        }
        this.status = status;
        this.modified = true;
        this.statusOrBodyModified = true;
        buffer.clear();
        if (message != null && !message.isEmpty()) {
            if (!headers.contains(HttpHeaderNames.CONTENT_TYPE)) {
                headers.set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
            }
            buffer.writeBytes(message.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Override
    public void flushBuffer()
            throws IOException
    {
        if (writer != null && !flushingWriter) {
            flushingWriter = true;
            try {
                writer.flush();
            }
            finally {
                flushingWriter = false;
            }
        }
        if (compressingStream != null) {
            compressingStream.flush();
        }
        flushBufferInternal();
    }

    private void flushBufferInternal()
            throws IOException
    {
        if (suppressStreamFlush) {
            return;
        }
        if (h2Writer != null ? !h2Writer.isStreamActive() : !ctx.channel().isActive()) {
            throw new IOException("Client connection closed");
        }
        if (!streaming) {
            startStreaming();
        }
        flushBufferedChunk();
    }

    private void flushWriterToBuffer()
    {
        if (writer != null && !flushingWriter) {
            flushingWriter = true;
            suppressStreamFlush = true;
            try {
                writer.flush();
            }
            finally {
                suppressStreamFlush = false;
                flushingWriter = false;
            }
        }
    }

    @Override
    public boolean isCommitted()
    {
        return committed;
    }

    public boolean isStreaming()
    {
        return streaming;
    }

    public long getStreamedBytes()
    {
        return streamedBytes;
    }

    ChannelHandlerContext ctx()
    {
        return ctx;
    }

    boolean isHttp2()
    {
        return http2;
    }

    boolean isKeepAlive()
    {
        return keepAlive;
    }

    public void abort()
    {
        if (streamFinished) {
            release();
            return;
        }
        streamFinished = true;
        try {
            if (h2Writer != null) {
                h2Writer.resetStream();
            }
            else if (ctx.channel().isActive()) {
                ctx.close();
            }
        }
        finally {
            release();
        }
    }

    public void finishStream(Consumer<Throwable> onDone)
    {
        flushWriterToBuffer();
        if (streamFinished) {
            onDone.accept(null);
            return;
        }
        streamFinished = true;
        if (h2Writer != null ? !h2Writer.isStreamActive() : !ctx.channel().isActive()) {
            release();
            onDone.accept(new IOException("Channel inactive"));
            return;
        }
        try {
            if (compressingStream != null) {
                finishingStream = true;
                try {
                    compressingStream.close();
                }
                finally {
                    finishingStream = false;
                    compressingStream = null;
                }
            }
            flushBufferedChunk();
        }
        catch (IOException e) {
            release();
            onDone.accept(e);
            return;
        }
        if (h2Writer != null) {
            h2Writer.finishStream(onDone);
            release();
            return;
        }
        var future = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
        future.addListener(f -> {
            if (!keepAlive && !http2) {
                ctx.close();
            }
            onDone.accept(f.isSuccess() ? null : f.cause());
        });
        release();
    }

    public FullHttpResponse toFullHttpResponse()
    {
        return toFullHttpResponse(headRequest);
    }

    public FullHttpResponse toFullHttpResponse(boolean suppressBody)
    {
        flushWriterToBuffer();
        committed = true;
        ByteBuf body = suppressBody ? Unpooled.EMPTY_BUFFER : buffer.retain();
        if (!headers.contains(HttpHeaderNames.CONTENT_LENGTH) && status != 204 && status != 304) {
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, buffer.readableBytes());
        }
        if (!headers.contains(HttpHeaderNames.DATE)) {
            headers.set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        }
        if (!http2 && !headers.contains(HttpHeaderNames.CONNECTION)) {
            headers.set(HttpHeaderNames.CONNECTION, keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
        FullHttpResponse response = new DefaultFullHttpResponse(
                protocolVersion,
                HttpResponseStatus.valueOf(status),
                body,
                headers,
                EmptyHttpHeaders.INSTANCE);
        release();
        return response;
    }

    public void release()
    {
        if (!released) {
            released = true;
            if (buffer.refCnt() > 0) {
                buffer.release();
            }
        }
    }

    private void startStreaming()
            throws IOException
    {
        streaming = true;
        committed = true;
        if (!headers.contains(HttpHeaderNames.DATE)) {
            headers.set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        }
        byte[] buffered = null;
        OutputStream wrapped = null;
        if (!headRequest && status != 204 && status != 304 && compressor != null && acceptEncoding != null) {
            String encoding = compressor.selectStreamingEncoding(acceptEncoding, headers);
            if (encoding != null) {
                if (buffer.readableBytes() > 0) {
                    buffered = new byte[buffer.readableBytes()];
                    buffer.readBytes(buffered);
                    buffer.clear();
                }
                wrapped = compressor.wrapStream(encoding, rawOutputStream);
                compressor.prepareCompressedHeaders(headers, encoding);
                this.compressingStream = wrapped;
            }
        }
        if (!http2 && !headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            if (HttpVersion.HTTP_1_0.equals(protocolVersion)) {
                keepAlive = false;
            }
            else {
                headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            }
        }
        if (!http2) {
            headers.set(HttpHeaderNames.CONNECTION, keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
        // Always write headers before writing any buffered bytes into the compressing stream
        // so compressed chunks cannot flush ahead of the HTTP response headers.
        if (h2Writer != null) {
            h2Writer.writeStreamHeaders(HttpResponseStatus.valueOf(status), headers);
        }
        else {
            ctx.write(new DefaultHttpResponse(protocolVersion, HttpResponseStatus.valueOf(status), headers));
        }
        if (wrapped != null && buffered != null) {
            boolean prevSuppress = suppressStreamFlush;
            suppressStreamFlush = true;
            try {
                wrapped.write(buffered);
            }
            finally {
                suppressStreamFlush = prevSuppress;
            }
        }
    }

    private void flushBufferedChunk()
            throws IOException
    {
        int readable = buffer.readableBytes();
        if (readable <= 0) {
            if (h2Writer == null) {
                ctx.flush();
            }
            return;
        }
        if (h2Writer != null ? !h2Writer.isStreamActive() : !ctx.channel().isActive()) {
            buffer.clear();
            throw new IOException("Client connection closed");
        }
        streamedBytes += readable;
        if (headRequest) {
            buffer.clear();
            if (h2Writer == null) {
                ctx.flush();
            }
            return;
        }
        awaitWritable();
        ByteBuf chunk = ctx.alloc().buffer(readable);
        chunk.writeBytes(buffer, buffer.readerIndex(), readable);
        buffer.clear();
        if (h2Writer != null) {
            h2Writer.writeStreamChunk(chunk);
            return;
        }
        ctx.writeAndFlush(new DefaultHttpContent(chunk));
    }

    private void awaitWritable()
            throws IOException
    {
        if (ctx.executor().inEventLoop()) {
            return;
        }
        if (h2Writer != null) {
            h2Writer.awaitWritable();
            return;
        }
        if (ctx.channel().isWritable()) {
            return;
        }
        Object lock = ctx.channel().attr(NettyRequestChannelHandler.HTTP1_WRITABILITY_LOCK).get();
        if (lock == null) {
            Object created = new Object();
            lock = ctx.channel().attr(NettyRequestChannelHandler.HTTP1_WRITABILITY_LOCK).setIfAbsent(created);
            if (lock == null) {
                lock = created;
            }
        }
        synchronized (lock) {
            while (ctx.channel().isActive() && !ctx.channel().isWritable()) {
                try {
                    lock.wait(50L);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for channel writability", e);
                }
            }
        }
        if (!ctx.channel().isActive()) {
            throw new IOException("Client connection closed");
        }
    }

    private final class DelegatingOutputStream
            extends OutputStream
    {
        @Override
        public void write(int b)
                throws IOException
        {
            modified = true;
            statusOrBodyModified = true;
            if (!streaming && buffer.readableBytes() + 1 > outputBufferSize) {
                startStreaming();
                if (compressingStream == null) {
                    flushBufferedChunk();
                }
            }
            OutputStream target = compressingStream != null ? compressingStream : rawOutputStream;
            target.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            if (len <= 0) {
                return;
            }
            modified = true;
            statusOrBodyModified = true;
            if (!streaming && (len > outputBufferSize / 4 || buffer.readableBytes() + len > outputBufferSize)) {
                startStreaming();
                if (compressingStream == null) {
                    flushBufferedChunk();
                }
            }
            OutputStream target = compressingStream != null ? compressingStream : rawOutputStream;
            target.write(b, off, len);
        }

        @Override
        public void flush()
                throws IOException
        {
            if (compressingStream != null) {
                compressingStream.flush();
            }
            flushBufferInternal();
        }
    }

    private final class ResponseOutputStream
            extends OutputStream
    {
        @Override
        public void write(int b)
                throws IOException
        {
            modified = true;
            statusOrBodyModified = true;
            buffer.writeByte(b);
            if (streaming && !finishingStream && buffer.readableBytes() >= outputBufferSize) {
                flushBufferedChunk();
            }
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            if (len <= 0) {
                return;
            }
            modified = true;
            statusOrBodyModified = true;
            buffer.writeBytes(b, off, len);
            if (streaming && !finishingStream && buffer.readableBytes() >= outputBufferSize) {
                flushBufferedChunk();
            }
        }

        @Override
        public void flush()
                throws IOException
        {
            if (!finishingStream) {
                flushBufferInternal();
            }
        }
    }
}
