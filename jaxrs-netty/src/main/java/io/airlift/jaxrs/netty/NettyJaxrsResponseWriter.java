package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.HttpResponseWrapper;
import io.airlift.http.server.netty.DirectHttp2ServerHandler;
import io.airlift.http.server.netty.NettyHttpResponse;
import io.airlift.jaxrs.ByteBufferListEntity;
import io.airlift.jaxrs.netty.JaxrsEntitySerializer.PreparedResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyContainerResponseContext;
import io.airlift.jaxrs.netty.routing.JaxrsContextRegistry;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.prepareResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.resolveMediaType;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.shouldEmitContentType;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeBuiltInEntity;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeEntityThroughInterceptors;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeJsonEntity;

/**
 * Serializes JAX-RS {@link Response} objects and {@link HttpResponse} instances onto Netty HTTP/1.1
 * and HTTP/2 transports with compression, streaming abort handling, and single-settlement callbacks.
 */
final class NettyJaxrsResponseWriter
{
    private static final Logger log = Logger.get(NettyJaxrsResponseWriter.class);
    static final String NO_SNIFF_HEADER = "X-Content-Type-Options";
    static final String NO_SNIFF_VALUE = "nosniff";

    private final NettyJaxrsHandler handler;
    private final ProviderRegistry providers;
    private final HttpHeadersFactory headersFactory;
    private final boolean hasCustomByteBufferListWriter;

    NettyJaxrsResponseWriter(
            NettyJaxrsHandler handler,
            ProviderRegistry providers,
            HttpHeadersFactory headersFactory,
            boolean hasCustomByteBufferListWriter)
    {
        this.handler = handler;
        this.providers = providers;
        this.headersFactory = headersFactory;
        this.hasCustomByteBufferListWriter = hasCustomByteBufferListWriter;
    }

    void writeJaxrsResponse(
            NettyJaxrsHandler.RequestState state,
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Consumer<Throwable> onWriteComplete)
    {
        if (requestContext.getSecurityContext() != null) {
            handler.recordUser(state.requestLogEntry(), requestContext.getSecurityContext().getUserPrincipal());
        }

        Object rawEntity = response.getEntity();
        if (providers.getResponseFilters().isEmpty()
                && providers.getWriterInterceptors().isEmpty()
                && (rawEntity == null || (rawEntity instanceof ByteBufferListEntity && !hasCustomByteBufferListWriter))) {
            writeDirectResponse(state, response, invoker, negotiatedMediaType, onWriteComplete);
            return;
        }

        LazyByteBufOutputStream baseStream = new LazyByteBufOutputStream(state.ctx().alloc());
        PreparedResponse prepared;
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            prepared = prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);
        }
        catch (Throwable t) {
            baseStream.releaseIfAllocated();
            log.error(t, "Error executing ContainerResponseFilter");
            sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", state.keepAlive(), null, reportFailure(onWriteComplete, t));
            return;
        }

        NettyContainerResponseContext responseContext = prepared.responseContext();
        Object entity = prepared.entity();
        MediaType effectiveMediaType = prepared.effectiveMediaType() == null ? MediaType.APPLICATION_OCTET_STREAM_TYPE : prepared.effectiveMediaType();

        if ((entity instanceof StreamingOutput || entity instanceof InputStream)
                && !prepared.streamReplacedByFilter()
                && prepared.writerInterceptors().isEmpty()
                && !state.headRequest()
                && providers.findMessageBodyWriter(
                entity.getClass(),
                responseContext.getEntityType() != null ? responseContext.getEntityType() : entity.getClass(),
                responseContext.getEntityAnnotations(),
                effectiveMediaType) == null) {
            baseStream.releaseIfAllocated();
            writeStreamingEntity(state, responseContext.getStatus(), responseContext.getHeaders(), prepared.effectiveMediaType(), entity, onWriteComplete);
            return;
        }

        ByteBuf content = Unpooled.EMPTY_BUFFER;
        int contentLength = 0;
        boolean bufferOwnedByResponse = false;

        if (entity != null) {
            try {
                boolean canZeroCopy = !prepared.streamReplacedByFilter()
                        && prepared.writerInterceptors().isEmpty()
                        && (entity instanceof ByteBufferListEntity || entity instanceof ByteBuffer)
                        && providers.findMessageBodyWriter(
                        entity.getClass(),
                        responseContext.getEntityType() != null ? responseContext.getEntityType() : entity.getClass(),
                        responseContext.getEntityAnnotations(),
                        effectiveMediaType) == null;
                ByteBuf zeroCopy = canZeroCopy ? toZeroCopyByteBuf(entity) : null;
                if (zeroCopy != null) {
                    contentLength = zeroCopy.readableBytes();
                    if (state.headRequest()) {
                        zeroCopy.release();
                    }
                    else {
                        content = zeroCopy;
                    }
                }
                else {
                    try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
                        writeEntityThroughInterceptors(
                                providers,
                                entity,
                                requestContext,
                                responseContext,
                                invoker,
                                prepared.effectiveMediaType(),
                                prepared.entityStream(),
                                prepared.writerInterceptors(),
                                prepared.streamReplacedByFilter());
                    }
                    ByteBuf written = baseStream.bufferOrNull();
                    if (written != null) {
                        contentLength = written.readableBytes();
                        if (!state.headRequest()) {
                            content = written;
                            bufferOwnedByResponse = true;
                        }
                    }
                }
            }
            catch (Throwable t) {
                log.error(t, "Error serializing response entity");
                baseStream.releaseIfAllocated();
                sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
                return;
            }
            finally {
                if (!bufferOwnedByResponse) {
                    baseStream.releaseIfAllocated();
                }
            }
        }
        else {
            baseStream.releaseIfAllocated();
        }

        try {
            if (state.h2Writer() != null) {
                Http2Headers headers = buildHttp2Headers(responseContext.getHeaders(), responseContext.getStatus(), contentLength);
                finishAndWriteHttp2(state, HttpResponseStatus.valueOf(responseContext.getStatus()), headers, content, onWriteComplete);
                return;
            }
            HttpHeaders headers = buildNettyHeaders(responseContext.getHeaders(), responseContext.getStatus(), contentLength, state);
            finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.valueOf(responseContext.getStatus()), content, headers, EmptyHttpHeaders.INSTANCE), onWriteComplete);
        }
        catch (Throwable t) {
            if (content.refCnt() > 0) {
                content.release();
            }
            log.error(t, "Error building response headers");
            sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
        }
    }

    void populateHttpResponseFromJaxrs(
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            HttpResponse httpResponse)
            throws IOException
    {
        OutputStream baseStream = httpResponse.getOutputStream();
        PreparedResponse prepared;
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            prepared = prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);
        }
        NettyContainerResponseContext responseContext = prepared.responseContext();

        httpResponse.setStatus(responseContext.getStatus());
        Set<String> copiedHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        copyHeadersToHttpResponse(responseContext, httpResponse, copiedHeaders);

        if (prepared.entity() != null) {
            Runnable syncHeaders = prepared.writerInterceptors().isEmpty()
                    ? null
                    : () -> copyHeadersToHttpResponse(responseContext, httpResponse, copiedHeaders);
            HeaderSyncOutputStream targetStream = new HeaderSyncOutputStream(prepared.entityStream(), syncHeaders);
            try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
                writeEntityThroughInterceptors(
                        providers,
                        prepared.entity(),
                        requestContext,
                        responseContext,
                        invoker,
                        prepared.effectiveMediaType(),
                        targetStream,
                        prepared.writerInterceptors(),
                        prepared.streamReplacedByFilter());
                if (syncHeaders != null && !httpResponse.isCommitted()) {
                    syncHeaders.run();
                }
            }
            catch (Throwable t) {
                log.debug(t, "Error writing response entity");
                if (t instanceof IOException ioe) {
                    throw ioe;
                }
                if (t instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException(t);
            }
        }
    }

    NettyHttpResponse createHttpResponse(NettyJaxrsHandler.RequestState state)
    {
        return handler.newHttpResponse(state);
    }

    void finishHttpResponse(NettyJaxrsHandler.RequestState state, NettyHttpResponse httpResponse, boolean suppressBody, Consumer<Throwable> onWriteComplete)
    {
        if (httpResponse.isStreaming()) {
            handler.completeStreamedResponse(httpResponse, state.requestLogEntry(), onWriteComplete);
        }
        else {
            FullHttpResponse nettyResponse = httpResponse.toFullHttpResponse(suppressBody);
            finishAndWrite(state, nettyResponse, onWriteComplete);
        }
    }

    void abortStreamed(NettyJaxrsHandler.RequestState state, NettyHttpResponse httpResponse, Throwable cause, Consumer<Throwable> onWriteComplete)
    {
        handler.failStreamedResponse(httpResponse, cause, state.requestLogEntry(), onWriteComplete);
    }

    void finishAndWrite(NettyJaxrsHandler.RequestState state, FullHttpResponse response, Consumer<Throwable> onWriteComplete)
    {
        handler.emitResponse(state, response, onWriteComplete);
    }

    void finishAndWriteHttp2(NettyJaxrsHandler.RequestState state, HttpResponseStatus status, Http2Headers headers, ByteBuf content, Consumer<Throwable> onWriteComplete)
    {
        handler.emitHttp2Response(state, status, headers, content, onWriteComplete);
    }

    void sendPlainError(NettyJaxrsHandler.RequestState state, HttpResponseStatus status, String message, boolean keepAlive, String acceptEncoding, Consumer<Throwable> onWriteComplete)
    {
        handler.emitPlainError(state, status, message, keepAlive, acceptEncoding, onWriteComplete);
    }

    Consumer<Throwable> cancellationSettlingWriteListener(NettyJaxrsHandler.RequestState state, CompletableFuture<Void> cancelFuture)
    {
        return writeError -> handler.settleRequestCancellation(state, cancelFuture, writeError);
    }

    static Consumer<Throwable> reportFailure(Consumer<Throwable> onWriteComplete, Throwable failure)
    {
        return onWriteComplete == null ? null : writeErr -> onWriteComplete.accept(writeErr != null ? writeErr : failure);
    }

    HttpHeaders buildNettyHeaders(Map<String, List<Object>> metadata, int statusCode, int contentLength, NettyJaxrsHandler.RequestState state)
    {
        HttpHeaders headers = headersFactory.newHeaders();
        for (Map.Entry<String, List<Object>> entry : metadata.entrySet()) {
            for (Object val : entry.getValue()) {
                if (val != null) {
                    headers.add(entry.getKey(), HeaderUtil.toHeaderString(val));
                }
            }
        }
        if (statusCode != 204 && statusCode != 304 && !headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        addConnectionHeader(headers, state);
        return headers;
    }

    Http2Headers buildHttp2Headers(Map<String, List<Object>> metadata, int statusCode, int contentLength)
    {
        DefaultHttp2Headers headers = new DefaultHttp2Headers(false);
        for (Map.Entry<String, List<Object>> entry : metadata.entrySet()) {
            String rawName = entry.getKey();
            if (DirectHttp2ServerHandler.isConnectionSpecificHeader(rawName)) {
                continue;
            }
            CharSequence lowerName = DirectHttp2ServerHandler.toLowerCaseAscii(rawName);
            for (Object val : entry.getValue()) {
                if (val != null) {
                    headers.add(lowerName, HeaderUtil.toHeaderString(val));
                }
            }
        }
        if (statusCode != 204 && statusCode != 304 && !headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        return headers;
    }

    void addConnectionHeader(HttpHeaders headers, NettyJaxrsHandler.RequestState state)
    {
        if (!state.http2()) {
            headers.set(HttpHeaderNames.CONNECTION, state.keepAlive() ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
    }

    static boolean isHttpResponseStatusOrBodyModified(HttpResponse response)
    {
        if (response.isCommitted()) {
            return true;
        }
        HttpResponse current = response;
        while (current instanceof HttpResponseWrapper wrapper && !(current instanceof NettyHttpResponse)) {
            current = wrapper.getResponse();
        }
        return current instanceof NettyHttpResponse nettyResponse && nettyResponse.isStatusOrBodyModified();
    }

    static ByteBuf toZeroCopyByteBuf(Object entity)
    {
        if (entity instanceof ByteBufferListEntity bufferList) {
            List<ByteBuffer> buffers = bufferList.buffers();
            if (buffers.isEmpty()) {
                return Unpooled.EMPTY_BUFFER;
            }
            if (buffers.size() == 1) {
                return Unpooled.wrappedBuffer(buffers.getFirst());
            }
            return Unpooled.wrappedBuffer(buffers.size(), buffers.toArray(ByteBuffer[]::new));
        }
        if (entity instanceof ByteBuffer buffer) {
            return buffer.hasRemaining() ? Unpooled.wrappedBuffer(buffer) : Unpooled.EMPTY_BUFFER;
        }
        return null;
    }

    private static void copyHeadersToHttpResponse(NettyContainerResponseContext responseContext, HttpResponse httpResponse, Set<String> copiedHeaders)
    {
        if (httpResponse.isCommitted()) {
            return;
        }
        Map<String, List<Object>> currentHeaders = responseContext.getHeaders();
        Iterator<String> it = copiedHeaders.iterator();
        while (it.hasNext()) {
            String previous = it.next();
            if (!currentHeaders.containsKey(previous)) {
                httpResponse.setHeader(previous, null);
                it.remove();
            }
        }
        for (Map.Entry<String, List<Object>> entry : currentHeaders.entrySet()) {
            boolean first = true;
            for (Object val : entry.getValue()) {
                if (val != null) {
                    String headerVal = HeaderUtil.toHeaderString(val);
                    if (first) {
                        httpResponse.setHeader(entry.getKey(), headerVal);
                        copiedHeaders.add(entry.getKey());
                        first = false;
                    }
                    else {
                        httpResponse.addHeader(entry.getKey(), headerVal);
                    }
                }
            }
            if (first && copiedHeaders.remove(entry.getKey())) {
                httpResponse.setHeader(entry.getKey(), null);
            }
        }
    }

    private static final class LazyByteBufOutputStream
            extends OutputStream
    {
        private final ByteBufAllocator allocator;
        private ByteBuf buffer;
        private ByteBufOutputStream delegate;

        LazyByteBufOutputStream(ByteBufAllocator allocator)
        {
            this.allocator = allocator;
        }

        private ByteBufOutputStream ensureOpen()
        {
            if (delegate == null) {
                buffer = allocator.buffer(256);
                delegate = new ByteBufOutputStream(buffer);
            }
            return delegate;
        }

        ByteBuf bufferOrNull()
        {
            return buffer;
        }

        void releaseIfAllocated()
        {
            if (buffer != null && buffer.refCnt() > 0) {
                buffer.release();
            }
        }

        @Override
        public void write(int b)
                throws IOException
        {
            ensureOpen().write(b);
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            ensureOpen().write(b, off, len);
        }

        @Override
        public void flush()
                throws IOException
        {
            if (delegate != null) {
                delegate.flush();
            }
        }

        @Override
        public void close()
                throws IOException
        {
            if (delegate != null) {
                delegate.close();
            }
        }
    }

    void writeDirectResponse(
            NettyJaxrsHandler.RequestState state,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Consumer<Throwable> onWriteComplete)
    {
        Object entity = response.getEntity();
        MediaType effectiveMediaType = resolveMediaType(response.getMediaType(), invoker, negotiatedMediaType, entity);

        if ((entity instanceof StreamingOutput || entity instanceof InputStream) && !state.headRequest()) {
            writeStreamingEntity(state, response.getStatus(), response.getMetadata(), effectiveMediaType, entity, onWriteComplete);
            return;
        }

        ByteBuf content = Unpooled.EMPTY_BUFFER;
        int contentLength = 0;
        boolean jsonWritten = false;
        if (entity != null) {
            try {
                SerializedEntity serialized = serializeDirectEntity(state, invoker, entity, effectiveMediaType);
                jsonWritten = serialized.jsonWritten();
                contentLength = serialized.buffer().readableBytes();
                if (state.headRequest()) {
                    serialized.buffer().release();
                }
                else {
                    content = serialized.buffer();
                }
            }
            catch (Throwable t) {
                log.error(t, "Error serializing response entity");
                sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
                return;
            }
        }

        try {
            if (state.h2Writer() != null) {
                Http2Headers headers = buildHttp2Headers(response.getMetadata(), response.getStatus(), contentLength);
                if (effectiveMediaType != null
                        && !headers.contains(HttpHeaderNames.CONTENT_TYPE)
                        && shouldEmitContentType(entity, state.headRequest(), response.getStatus(), invoker, negotiatedMediaType)) {
                    headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveMediaType));
                }
                if (jsonWritten && providers.hasBuiltInJsonMapper() && !headers.contains("x-content-type-options")) {
                    headers.set("x-content-type-options", NO_SNIFF_VALUE);
                }
                finishAndWriteHttp2(state, HttpResponseStatus.valueOf(response.getStatus()), headers, content, onWriteComplete);
                return;
            }
            HttpHeaders headers = buildNettyHeaders(response.getMetadata(), response.getStatus(), contentLength, state);
            if (effectiveMediaType != null
                    && !headers.contains(HttpHeaderNames.CONTENT_TYPE)
                    && shouldEmitContentType(entity, state.headRequest(), response.getStatus(), invoker, negotiatedMediaType)) {
                headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveMediaType));
            }
            if (jsonWritten && providers.hasBuiltInJsonMapper() && !headers.contains(NO_SNIFF_HEADER)) {
                headers.set(NO_SNIFF_HEADER, NO_SNIFF_VALUE);
            }
            finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.valueOf(response.getStatus()), content, headers, EmptyHttpHeaders.INSTANCE), onWriteComplete);
        }
        catch (Throwable t) {
            if (content.refCnt() > 0) {
                content.release();
            }
            log.error(t, "Error building response headers");
            sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
        }
    }

    void writeStreamingEntity(
            NettyJaxrsHandler.RequestState state,
            int statusCode,
            Map<String, List<Object>> metadata,
            MediaType effectiveMediaType,
            Object entity,
            Consumer<Throwable> onWriteComplete)
    {
        NettyHttpResponse streamResponse = createHttpResponse(state);
        streamResponse.setStatus(statusCode);
        for (Map.Entry<String, List<Object>> entry : metadata.entrySet()) {
            for (Object val : entry.getValue()) {
                if (val != null) {
                    streamResponse.addHeader(entry.getKey(), HeaderUtil.toHeaderString(val));
                }
            }
        }
        if (effectiveMediaType != null && !streamResponse.containsHeader(HttpHeaderNames.CONTENT_TYPE.toString())) {
            streamResponse.setHeader(HttpHeaderNames.CONTENT_TYPE.toString(), HeaderUtil.mediaTypeToString(effectiveMediaType));
        }
        try {
            writeBuiltInEntity(entity, streamResponse.getOutputStream(), effectiveMediaType);
            finishHttpResponse(state, streamResponse, state.headRequest(), onWriteComplete);
        }
        catch (Throwable t) {
            log.error(t, "Error streaming response entity");
            Consumer<Throwable> failure = reportFailure(onWriteComplete, t);
            if (streamResponse.isStreaming()) {
                abortStreamed(state, streamResponse, t, failure);
            }
            else {
                streamResponse.release();
                sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, failure);
            }
        }
        finally {
            streamResponse.release();
        }
    }

    private SerializedEntity serializeDirectEntity(
            NettyJaxrsHandler.RequestState state,
            ResourceMethodInvoker invoker,
            Object entity,
            MediaType effectiveMediaType)
            throws IOException
    {
        ByteBuf zeroCopy = toZeroCopyByteBuf(entity);
        if (zeroCopy != null) {
            return new SerializedEntity(zeroCopy, false);
        }
        ByteBuf buffer = state.ctx().alloc().buffer(256);
        boolean success = false;
        boolean jsonWritten = false;
        try {
            try (OutputStream out = new ByteBufOutputStream(buffer)) {
                if (!writeBuiltInEntity(entity, out, effectiveMediaType)) {
                    writeJsonEntity(providers, invoker, entity, out);
                    jsonWritten = true;
                }
            }
            success = true;
            return new SerializedEntity(buffer, jsonWritten);
        }
        finally {
            if (!success && buffer.refCnt() > 0) {
                buffer.release();
            }
        }
    }

    private record SerializedEntity(ByteBuf buffer, boolean jsonWritten) {}

    private static final class HeaderSyncOutputStream
            extends OutputStream
    {
        private final OutputStream delegate;
        private final Runnable syncHeaders;
        private boolean synced;

        HeaderSyncOutputStream(OutputStream delegate, Runnable syncHeaders)
        {
            this.delegate = delegate;
            this.syncHeaders = syncHeaders;
        }

        private void ensureSynced()
        {
            if (!synced) {
                synced = true;
                if (syncHeaders != null) {
                    syncHeaders.run();
                }
            }
        }

        @Override
        public void write(int b)
                throws IOException
        {
            ensureSynced();
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            ensureSynced();
            delegate.write(b, off, len);
        }

        @Override
        public void flush()
                throws IOException
        {
            ensureSynced();
            delegate.flush();
        }

        @Override
        public void close()
                throws IOException
        {
            ensureSynced();
            delegate.close();
        }
    }
}
