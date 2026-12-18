package io.airlift.http.server.netty.servlet;

import io.airlift.http.server.netty.HttpDateFormatter;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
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
import io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import io.netty.handler.codec.http.cookie.ServerCookieEncoder;
import io.netty.util.ReferenceCountUtil;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Collection;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

public final class NettyHttpServletResponse
        extends HttpServletResponseWrapper
{
    private static final DefaultHttpHeadersFactory HEADERS_FACTORY = DefaultHttpHeadersFactory.headersFactory();
    private static final HttpServletResponse UNSUPPORTED_DELEGATE = (HttpServletResponse) Proxy.newProxyInstance(
            NettyHttpServletResponse.class.getClassLoader(),
            new Class<?>[] {HttpServletResponse.class},
            (_, method, _) -> {
                throw new UnsupportedOperationException("HttpServletResponse." + method.getName() + " is not supported");
            });

    private final ByteBufAllocator allocator;
    private final ChannelHandlerContext channelCtx;
    private final HttpVersion protocolVersion;
    private final boolean keepAlive;
    private final boolean http2;
    private final boolean headRequest;
    private final HttpHeaders headers = HEADERS_FACTORY.newHeaders();
    private final int outputBufferSize;
    private final int aggregationSize;
    private final int maxResponseHeaderSize;
    private int status = SC_OK;
    private String contentType;
    private Charset characterEncoding = StandardCharsets.UTF_8;
    private boolean explicitCharset;
    private Locale locale = Locale.getDefault();
    private ByteBuf bodyBuffer;
    private ByteBufServletOutputStream outputStream;
    private PrintWriter writer;
    private boolean committed;
    private boolean modified;
    private boolean chunkedRequired;
    private boolean streamed;
    private boolean streamFinished;
    private boolean finalizing;
    private boolean forceCloseOnStreamEnd;
    private long streamedBytes;

    public NettyHttpServletResponse(
            ChannelHandlerContext channelCtx,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            int outputBufferSize,
            int maxResponseHeaderSize)
    {
        super(UNSUPPORTED_DELEGATE);
        this.channelCtx = requireNonNull(channelCtx, "channelCtx is null");
        this.allocator = channelCtx.alloc();
        this.protocolVersion = requireNonNull(protocolVersion, "protocolVersion is null");
        this.keepAlive = keepAlive;
        this.http2 = http2;
        this.headRequest = headRequest;
        this.outputBufferSize = outputBufferSize > 0 ? outputBufferSize : 32 * 1024;
        this.aggregationSize = Math.max(1024, this.outputBufferSize / 4);
        this.maxResponseHeaderSize = Math.max(0, maxResponseHeaderSize);
    }

    public boolean isStreamed()
    {
        return streamed;
    }

    public long getStreamedBytes()
    {
        return streamedBytes;
    }

    public boolean isModified()
    {
        return modified || committed || streamed || (bodyBuffer != null && bodyBuffer.readableBytes() > 0);
    }

    public ByteBuf ensureBuffer()
    {
        if (bodyBuffer == null) {
            bodyBuffer = allocator.buffer(256);
        }
        return bodyBuffer;
    }

    public void finishStream(Consumer<Throwable> onSettled)
            throws IOException
    {
        if (!streamed || streamFinished) {
            if (onSettled != null) {
                onSettled.accept(null);
            }
            return;
        }
        streamFinished = true;
        if (writer != null) {
            finalizing = true;
            writer.flush();
            finalizing = false;
        }
        flushBufferedChunk(false);
        writeLastContent(onSettled);
    }

    public FullHttpResponse toFullHttpResponse(HttpVersion version, boolean keepAlive, boolean http2, boolean headFallback)
    {
        if (writer != null) {
            finalizing = true;
            writer.flush();
            finalizing = false;
        }
        boolean bodyless = headFallback || headRequest || status == SC_NO_CONTENT || status == SC_NOT_MODIFIED;
        ByteBuf content = Unpooled.EMPTY_BUFFER;
        int contentLength = 0;
        if (bodyBuffer != null) {
            contentLength = bodyBuffer.readableBytes();
            if (bodyless) {
                bodyBuffer.release();
            }
            else {
                content = bodyBuffer;
            }
            bodyBuffer = null;
            if (outputStream != null) {
                outputStream.resetDelegate();
            }
        }
        HttpHeaders snapshot = HEADERS_FACTORY.newHeaders();
        snapshot.add(headers);
        if (contentType != null && !snapshot.contains(HttpHeaderNames.CONTENT_TYPE)) {
            snapshot.set(HttpHeaderNames.CONTENT_TYPE, effectiveContentTypeHeader());
        }
        if (!snapshot.contains(HttpHeaderNames.DATE)) {
            snapshot.set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        }
        boolean isHttp10 = HttpVersion.HTTP_1_0.equals(version);
        if (chunkedRequired && !http2 && !isHttp10 && status != SC_NO_CONTENT && status != SC_NOT_MODIFIED) {
            snapshot.remove(HttpHeaderNames.CONTENT_LENGTH);
            snapshot.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        }
        else if (status != SC_NO_CONTENT && status != SC_NOT_MODIFIED && !snapshot.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            snapshot.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        if (!http2) {
            snapshot.set(HttpHeaderNames.CONNECTION, keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
        committed = true;
        return new DefaultFullHttpResponse(
                version,
                HttpResponseStatus.valueOf(status),
                content,
                snapshot,
                EmptyHttpHeaders.INSTANCE);
    }

    public void release()
    {
        if (bodyBuffer != null) {
            if (bodyBuffer.refCnt() > 0) {
                bodyBuffer.release();
            }
            bodyBuffer = null;
        }
        if (outputStream != null) {
            outputStream.resetDelegate();
        }
    }

    private void flushToChannel()
            throws IOException
    {
        if (channelCtx == null) {
            committed = true;
            return;
        }
        if (!channelCtx.channel().isActive() || channelCtx.executor().isShuttingDown()) {
            release();
            throw new IOException("Client connection closed");
        }
        if (!streamed) {
            HttpHeaders snapshot = HEADERS_FACTORY.newHeaders();
            snapshot.add(headers);
            if (contentType != null && !snapshot.contains(HttpHeaderNames.CONTENT_TYPE)) {
                snapshot.set(HttpHeaderNames.CONTENT_TYPE, effectiveContentTypeHeader());
            }
            if (!snapshot.contains(HttpHeaderNames.DATE)) {
                snapshot.set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
            }
            boolean isHttp10 = HttpVersion.HTTP_1_0.equals(protocolVersion);
            if (!http2) {
                boolean hasLength = snapshot.contains(HttpHeaderNames.CONTENT_LENGTH);
                if (status != SC_NO_CONTENT && status != SC_NOT_MODIFIED && !hasLength) {
                    if (isHttp10) {
                        forceCloseOnStreamEnd = true;
                    }
                    else {
                        snapshot.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                    }
                }
                boolean effectiveKeepAlive = keepAlive && !forceCloseOnStreamEnd;
                snapshot.set(HttpHeaderNames.CONNECTION, effectiveKeepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
            }
            if (maxResponseHeaderSize > 0 && estimateHeaderSize(snapshot) > maxResponseHeaderSize) {
                throw new IOException("Response headers too large");
            }
            DefaultHttpResponse head = new DefaultHttpResponse(protocolVersion, HttpResponseStatus.valueOf(status), snapshot);
            streamed = true;
            committed = true;
            writeOnEventLoop(head, false);
        }
        flushBufferedChunk(true);
    }

    private static int estimateHeaderSize(HttpHeaders hdrs)
    {
        int size = 0;
        for (Map.Entry<String, String> entry : hdrs) {
            size += entry.getKey().length() + entry.getValue().length() + 4;
        }
        return size;
    }

    private void flushBufferedChunk(boolean flushChannel)
            throws IOException
    {
        if (bodyBuffer == null || bodyBuffer.readableBytes() == 0) {
            if (flushChannel && channelCtx != null && channelCtx.channel().isActive() && !channelCtx.executor().isShuttingDown()) {
                executeOnEventLoop(channelCtx::flush);
            }
            return;
        }
        ByteBuf chunk = bodyBuffer;
        bodyBuffer = null;
        if (outputStream != null) {
            outputStream.resetDelegate();
        }
        int readable = chunk.readableBytes();
        if (headRequest || status == SC_NO_CONTENT || status == SC_NOT_MODIFIED) {
            chunk.release();
            return;
        }
        streamedBytes += readable;
        if (channelCtx == null || !channelCtx.channel().isActive() || channelCtx.executor().isShuttingDown()) {
            chunk.release();
            throw new IOException("Client connection closed");
        }
        writeOnEventLoop(new DefaultHttpContent(chunk), flushChannel);
    }

    private void writeLastContent(Consumer<Throwable> onSettled)
    {
        if (channelCtx == null || !channelCtx.channel().isActive() || channelCtx.executor().isShuttingDown()) {
            if (onSettled != null) {
                onSettled.accept(new IOException("Channel inactive"));
            }
            return;
        }
        boolean closeAfter = (!keepAlive || forceCloseOnStreamEnd) && !http2;
        Runnable action = () -> {
            if (!channelCtx.channel().isActive()) {
                if (onSettled != null) {
                    onSettled.accept(new IOException("Channel inactive"));
                }
                return;
            }
            var future = channelCtx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            future.addListener(f -> {
                if (onSettled != null) {
                    onSettled.accept(f.isSuccess() ? null : f.cause());
                }
                if (closeAfter) {
                    channelCtx.close();
                }
            });
        };
        try {
            if (channelCtx.executor().inEventLoop()) {
                action.run();
            }
            else {
                channelCtx.executor().execute(action);
            }
        }
        catch (RejectedExecutionException e) {
            if (onSettled != null) {
                onSettled.accept(e);
            }
        }
    }

    private void writeOnEventLoop(Object message, boolean flush)
            throws IOException
    {
        Runnable action = () -> {
            if (!channelCtx.channel().isActive()) {
                ReferenceCountUtil.release(message);
                return;
            }
            if (flush) {
                channelCtx.writeAndFlush(message);
            }
            else {
                channelCtx.write(message);
            }
        };
        try {
            if (channelCtx.executor().inEventLoop()) {
                action.run();
            }
            else {
                channelCtx.executor().execute(action);
            }
        }
        catch (RejectedExecutionException e) {
            ReferenceCountUtil.release(message);
            throw new IOException("Event loop shut down", e);
        }
    }

    private void executeOnEventLoop(Runnable action)
            throws IOException
    {
        try {
            if (channelCtx.executor().inEventLoop()) {
                action.run();
            }
            else {
                channelCtx.executor().execute(action);
            }
        }
        catch (RejectedExecutionException e) {
            throw new IOException("Event loop shut down", e);
        }
    }

    @Override
    public void addCookie(Cookie cookie)
    {
        requireNonNull(cookie, "cookie is null");
        if (committed) {
            return;
        }
        DefaultCookie nettyCookie = new DefaultCookie(cookie.getName(), cookie.getValue() == null ? "" : cookie.getValue());
        if (cookie.getPath() != null) {
            nettyCookie.setPath(cookie.getPath());
        }
        if (cookie.getDomain() != null) {
            nettyCookie.setDomain(cookie.getDomain());
        }
        if (cookie.getMaxAge() >= 0) {
            nettyCookie.setMaxAge(cookie.getMaxAge());
        }
        nettyCookie.setSecure(cookie.getSecure());
        nettyCookie.setHttpOnly(cookie.isHttpOnly());
        String sameSite = cookie.getAttribute("SameSite");
        if (sameSite != null) {
            for (SameSite value : SameSite.values()) {
                if (value.name().equalsIgnoreCase(sameSite)) {
                    nettyCookie.setSameSite(value);
                    break;
                }
            }
        }
        addHeader(HttpHeaderNames.SET_COOKIE.toString(), ServerCookieEncoder.STRICT.encode(nettyCookie));
    }

    @Override
    public boolean containsHeader(String name)
    {
        return headers.contains(name);
    }

    @Override
    public String encodeURL(String url)
    {
        return url;
    }

    @Override
    public String encodeRedirectURL(String url)
    {
        return url;
    }

    @Override
    public void sendError(int sc, String msg)
            throws IOException
    {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        resetBuffer();
        headers.remove(HttpHeaderNames.CONTENT_LENGTH);
        headers.remove(HttpHeaderNames.TRANSFER_ENCODING);
        chunkedRequired = false;
        setStatus(sc);
        if (msg != null && !msg.isEmpty()) {
            if (contentType == null) {
                setContentType("text/plain; charset=UTF-8");
            }
            ensureBuffer().writeCharSequence(msg, characterEncoding);
        }
        committed = true;
    }

    @Override
    public void sendError(int sc)
            throws IOException
    {
        sendError(sc, null);
    }

    @Override
    public void sendRedirect(String location)
    {
        sendRedirect(location, SC_FOUND, true);
    }

    @Override
    public void sendRedirect(String location, boolean clearBuffer)
    {
        sendRedirect(location, SC_FOUND, clearBuffer);
    }

    @Override
    public void sendRedirect(String location, int sc)
    {
        sendRedirect(location, sc, true);
    }

    @Override
    public void sendRedirect(String location, int sc, boolean clearBuffer)
    {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        if (clearBuffer) {
            resetBuffer();
        }
        setStatus(sc);
        setHeader(HttpHeaderNames.LOCATION.toString(), location);
        committed = true;
    }

    @Override
    public void setDateHeader(String name, long date)
    {
        setHeader(name, HttpDateFormatter.format(new Date(date)));
    }

    @Override
    public void addDateHeader(String name, long date)
    {
        addHeader(name, HttpDateFormatter.format(new Date(date)));
    }

    @Override
    public void setHeader(String name, String value)
    {
        if (committed) {
            return;
        }
        modified = true;
        if (value == null) {
            headers.remove(name);
        }
        else {
            headers.set(name, value);
        }
    }

    @Override
    public void addHeader(String name, String value)
    {
        if (committed) {
            return;
        }
        modified = true;
        if (value != null) {
            headers.add(name, value);
        }
    }

    @Override
    public void setIntHeader(String name, int value)
    {
        if (committed) {
            return;
        }
        modified = true;
        headers.setInt(name, value);
    }

    @Override
    public void addIntHeader(String name, int value)
    {
        if (committed) {
            return;
        }
        modified = true;
        headers.addInt(name, value);
    }

    @Override
    public void setStatus(int sc)
    {
        if (committed) {
            return;
        }
        this.status = sc;
        this.modified = true;
    }

    @Override
    public int getStatus()
    {
        return status;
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
    public String getCharacterEncoding()
    {
        return characterEncoding.name();
    }

    @Override
    public String getContentType()
    {
        return contentType != null ? contentType : headers.get(HttpHeaderNames.CONTENT_TYPE);
    }

    @Override
    public ServletOutputStream getOutputStream()
    {
        if (outputStream == null) {
            outputStream = new ByteBufServletOutputStream(this);
        }
        return outputStream;
    }

    @Override
    public PrintWriter getWriter()
    {
        if (writer == null) {
            writer = new PrintWriter(new OutputStreamWriter(getOutputStream(), characterEncoding), false);
            if (contentType != null && !committed) {
                headers.set(HttpHeaderNames.CONTENT_TYPE, effectiveContentTypeHeader());
            }
        }
        return writer;
    }

    @Override
    public void setCharacterEncoding(Charset encoding)
    {
        if (encoding != null) {
            setCharacterEncoding(encoding.name());
        }
    }

    @Override
    public void setCharacterEncoding(String charset)
    {
        if (charset != null && !committed && writer == null) {
            this.characterEncoding = Charset.forName(charset);
            this.explicitCharset = true;
            if (contentType != null) {
                headers.set(HttpHeaderNames.CONTENT_TYPE, effectiveContentTypeHeader());
            }
        }
    }

    @Override
    public void setContentLength(int len)
    {
        setIntHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), len);
    }

    @Override
    public void setContentLengthLong(long len)
    {
        setHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), Long.toString(len));
    }

    @Override
    public void setContentType(String type)
    {
        if (committed) {
            return;
        }
        this.contentType = type;
        if (type == null) {
            setHeader(HttpHeaderNames.CONTENT_TYPE.toString(), null);
            return;
        }
        if (writer == null) {
            Charset parsed = extractCharset(type);
            if (parsed != null) {
                this.characterEncoding = parsed;
                this.explicitCharset = true;
            }
            setHeader(HttpHeaderNames.CONTENT_TYPE.toString(), type);
        }
        else {
            // Once writer is obtained, keep writer's charset locked and reflect it in Content-Type
            setHeader(HttpHeaderNames.CONTENT_TYPE.toString(), replaceOrAppendCharset(type, characterEncoding.name()));
        }
    }

    private String effectiveContentTypeHeader()
    {
        if (contentType == null) {
            return null;
        }
        if ((writer != null || explicitCharset) && extractCharset(contentType) == null) {
            return contentType + ";charset=" + characterEncoding.name();
        }
        return contentType;
    }

    private static Charset extractCharset(String type)
    {
        int semi = type.indexOf(';');
        if (semi < 0) {
            return null;
        }
        for (String param : type.substring(semi + 1).split(";")) {
            int eq = param.indexOf('=');
            if (eq > 0 && "charset".equalsIgnoreCase(param.substring(0, eq).trim())) {
                String value = param.substring(eq + 1).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!value.isEmpty()) {
                    try {
                        return Charset.forName(value);
                    }
                    catch (IllegalCharsetNameException | UnsupportedCharsetException ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static String replaceOrAppendCharset(String type, String charsetName)
    {
        int semi = type.indexOf(';');
        if (semi < 0) {
            return type + ";charset=" + charsetName;
        }
        StringBuilder sb = new StringBuilder(type.substring(0, semi));
        for (String param : type.substring(semi + 1).split(";")) {
            int eq = param.indexOf('=');
            if (eq > 0 && "charset".equalsIgnoreCase(param.substring(0, eq).trim())) {
                continue;
            }
            if (!param.isBlank()) {
                sb.append(';').append(param);
            }
        }
        sb.append(";charset=").append(charsetName);
        return sb.toString();
    }

    @Override
    public void setBufferSize(int size) {}

    @Override
    public int getBufferSize()
    {
        return bodyBuffer == null ? 0 : bodyBuffer.capacity();
    }

    @Override
    public void flushBuffer()
            throws IOException
    {
        if (writer != null) {
            finalizing = true;
            writer.flush();
            finalizing = false;
        }
        flushToChannel();
    }

    @Override
    public void resetBuffer()
    {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        if (writer != null) {
            // Drain any pending buffered characters into bodyBuffer without committing, then clear
            finalizing = true;
            writer.flush();
            finalizing = false;
        }
        if (bodyBuffer != null) {
            bodyBuffer.clear();
        }
    }

    @Override
    public boolean isCommitted()
    {
        return committed;
    }

    @Override
    public void reset()
    {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        resetBuffer();
        headers.clear();
        status = SC_OK;
        contentType = null;
        chunkedRequired = false;
        modified = false;
    }

    @Override
    public void setLocale(Locale loc)
    {
        if (loc != null) {
            this.locale = loc;
        }
    }

    @Override
    public Locale getLocale()
    {
        return locale;
    }

    private static final class ByteBufServletOutputStream
            extends ServletOutputStream
    {
        private final NettyHttpServletResponse response;
        private ByteBufOutputStream delegate;

        ByteBufServletOutputStream(NettyHttpServletResponse response)
        {
            this.response = response;
        }

        private ByteBufOutputStream delegate()
        {
            if (delegate == null) {
                delegate = new ByteBufOutputStream(response.ensureBuffer());
            }
            return delegate;
        }

        void resetDelegate()
        {
            delegate = null;
        }

        @Override
        public boolean isReady()
        {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener)
        {
            throw new UnsupportedOperationException("Non-blocking Servlet WriteListener is not supported");
        }

        @Override
        public void write(int b)
                throws IOException
        {
            response.modified = true;
            delegate().write(b);
            if (response.bodyBuffer != null && response.bodyBuffer.readableBytes() > response.outputBufferSize) {
                response.chunkedRequired = true;
                if (response.streamed) {
                    response.flushBufferedChunk(true);
                }
            }
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            response.modified = true;
            if (len > response.aggregationSize) {
                response.chunkedRequired = true;
            }
            delegate().write(b, off, len);
            if (response.bodyBuffer != null && response.bodyBuffer.readableBytes() > response.outputBufferSize) {
                response.chunkedRequired = true;
                if (response.streamed) {
                    response.flushBufferedChunk(true);
                }
            }
        }

        @Override
        public void flush()
                throws IOException
        {
            if (delegate != null) {
                delegate.flush();
            }
            if (!response.finalizing) {
                response.chunkedRequired = true;
                response.flushToChannel();
            }
        }
    }
}
