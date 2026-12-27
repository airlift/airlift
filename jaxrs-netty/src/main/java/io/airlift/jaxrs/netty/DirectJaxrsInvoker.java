package io.airlift.jaxrs.netty;

import io.airlift.http.server.netty.NettyHttpResponse;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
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
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.mapException;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.resolveMediaType;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.shouldEmitContentType;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeBuiltInEntity;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeJsonEntity;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.NO_SNIFF_HEADER;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.NO_SNIFF_VALUE;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.reportFailure;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.toZeroCopyByteBuf;

/**
 * Direct invocation and serialization path for routes with no request/response filters,
 * interceptors, request context, cancellation, or async execution.
 */
final class DirectJaxrsInvoker
{
    private static final Logger log = Logger.get(DirectJaxrsInvoker.class);

    private final ProviderRegistry providers;
    private final HttpHeadersFactory headersFactory;
    private final boolean showStackTrace;
    private NettyJaxrsResponseWriter responseWriter;

    DirectJaxrsInvoker(ProviderRegistry providers, HttpHeadersFactory headersFactory, boolean showStackTrace)
    {
        this.providers = providers;
        this.headersFactory = headersFactory;
        this.showStackTrace = showStackTrace;
    }

    void attachResponseWriter(NettyJaxrsResponseWriter responseWriter)
    {
        this.responseWriter = responseWriter;
    }

    boolean canInvokeDirectly(ResourceMethodInvoker invoker)
    {
        return providers.getPreMatchingRequestFilters().isEmpty()
                && !invoker.hasMethodProviders()
                && providers.hasNoCustomWriters()
                && !invoker.requiresRequestContext()
                && !invoker.requiresCancellation()
                && !invoker.requiresHttpExchange()
                && !invoker.isSuspended()
                && !invoker.isManagedAsync()
                && !invoker.isCompletionStageReturn();
    }

    void invokeDirectly(NettyJaxrsHandler.RequestState state, Matched matched)
    {
        ResourceMethodInvoker invoker = matched.invoker();
        MediaType negotiated = matched.negotiatedMediaType();
        try {
            Object result = invoker.invoke(null, matched.pathParams(), null, null);
            if (result == null) {
                if (state.h2Writer() != null) {
                    responseWriter.finishAndWriteHttp2(state, HttpResponseStatus.NO_CONTENT, new DefaultHttp2Headers(false), Unpooled.EMPTY_BUFFER, null);
                    return;
                }
                HttpHeaders headers = headersFactory.newHeaders();
                responseWriter.addConnectionHeader(headers, state);
                responseWriter.finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.NO_CONTENT, Unpooled.EMPTY_BUFFER, headers, EmptyHttpHeaders.INSTANCE), null);
                return;
            }
            if (result instanceof Response response) {
                writeDirectResponse(state, response, invoker, negotiated, null);
                return;
            }
            if ((result instanceof StreamingOutput || result instanceof InputStream) && !state.headRequest()) {
                writeDirectResponse(state, Response.ok(result).build(), invoker, negotiated, null);
                return;
            }

            MediaType effectiveType = resolveMediaType(null, invoker, negotiated, result);
            SerializedEntity serialized = serializeDirectEntity(state, invoker, result, effectiveType);
            ByteBuf content = serialized.buffer();
            int contentLength = content.readableBytes();
            if (state.headRequest()) {
                content.release();
                content = Unpooled.EMPTY_BUFFER;
            }
            if (state.h2Writer() != null) {
                DefaultHttp2Headers headers = new DefaultHttp2Headers(false);
                headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveType));
                headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
                if (serialized.jsonWritten() && providers.hasBuiltInJsonMapper()) {
                    headers.set(NO_SNIFF_HEADER.toLowerCase(java.util.Locale.ROOT), NO_SNIFF_VALUE);
                }
                responseWriter.finishAndWriteHttp2(state, HttpResponseStatus.OK, headers, content, null);
                return;
            }
            HttpHeaders headers = headersFactory.newHeaders();
            headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveType));
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            if (serialized.jsonWritten() && providers.hasBuiltInJsonMapper()) {
                headers.set(NO_SNIFF_HEADER, NO_SNIFF_VALUE);
            }
            responseWriter.addConnectionHeader(headers, state);
            responseWriter.finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.OK, content, headers, EmptyHttpHeaders.INSTANCE), null);
        }
        catch (Throwable t) {
            writeDirectResponse(state, mapException(providers, t, showStackTrace, log), invoker, negotiated, null);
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
                responseWriter.sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
                return;
            }
        }

        try {
            if (state.h2Writer() != null) {
                Http2Headers headers = responseWriter.buildHttp2Headers(response.getMetadata(), response.getStatus(), contentLength);
                if (effectiveMediaType != null
                        && !headers.contains(HttpHeaderNames.CONTENT_TYPE)
                        && shouldEmitContentType(entity, state.headRequest(), response.getStatus(), invoker, negotiatedMediaType)) {
                    headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveMediaType));
                }
                if (jsonWritten && providers.hasBuiltInJsonMapper() && !headers.contains("x-content-type-options")) {
                    headers.set("x-content-type-options", NO_SNIFF_VALUE);
                }
                responseWriter.finishAndWriteHttp2(state, HttpResponseStatus.valueOf(response.getStatus()), headers, content, onWriteComplete);
                return;
            }
            HttpHeaders headers = responseWriter.buildNettyHeaders(response.getMetadata(), response.getStatus(), contentLength, state);
            if (effectiveMediaType != null
                    && !headers.contains(HttpHeaderNames.CONTENT_TYPE)
                    && shouldEmitContentType(entity, state.headRequest(), response.getStatus(), invoker, negotiatedMediaType)) {
                headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveMediaType));
            }
            if (jsonWritten && providers.hasBuiltInJsonMapper() && !headers.contains(NO_SNIFF_HEADER)) {
                headers.set(NO_SNIFF_HEADER, NO_SNIFF_VALUE);
            }
            responseWriter.finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.valueOf(response.getStatus()), content, headers, EmptyHttpHeaders.INSTANCE), onWriteComplete);
        }
        catch (Throwable t) {
            if (content.refCnt() > 0) {
                content.release();
            }
            log.error(t, "Error building response headers");
            responseWriter.sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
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
        NettyHttpResponse streamResponse = responseWriter.createHttpResponse(state);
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
            responseWriter.finishHttpResponse(state, streamResponse, state.headRequest(), onWriteComplete);
        }
        catch (Throwable t) {
            log.error(t, "Error streaming response entity");
            Consumer<Throwable> failure = reportFailure(onWriteComplete, t);
            if (streamResponse.isStreaming()) {
                responseWriter.abortStreamed(state, streamResponse, t, failure);
            }
            else {
                streamResponse.release();
                responseWriter.sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, failure);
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
}
