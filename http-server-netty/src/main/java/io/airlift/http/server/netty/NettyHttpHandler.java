package io.airlift.http.server.netty;

import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2StreamChannel;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@Sharable
public final class NettyHttpHandler
        extends NettyRequestChannelHandler
{
    private final HttpHandler filterChain;

    public NettyHttpHandler(NettyHandlerConfig config)
    {
        super(config);
        HttpHandler terminal = fallbackHandler.orElse((_, resp) -> resp.sendError(404, "Not Found"));
        this.filterChain = buildFilterChain(filters, terminal);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request)
    {
        dispatchRequest(ctx, request, ctx.channel() instanceof Http2StreamChannel);
    }

    @Override
    protected void handleDecodedRequest(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2, Http2ResponseWriter h2Writer)
    {
        handleRequest(ctx, request, http2, h2Writer);
    }

    @Override
    public void handleDirectHttp2Request(ChannelHandlerContext ctx, FullHttpRequest request, Http2ResponseWriter h2Writer)
    {
        handleRequest(ctx, request, true, h2Writer);
    }

    private void handleRequest(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2, Http2ResponseWriter h2Writer)
    {
        if (!tryBeginRequest(ctx)) {
            rejectDuringShutdown(ctx, request, http2, h2Writer);
            return;
        }
        boolean keepAlive = http2 || HttpUtil.isKeepAlive(request);
        boolean headRequest = HttpMethod.HEAD.equals(request.method());
        HttpVersion protocolVersion = request.protocolVersion();
        RequestLogEntry meta = requestLogger == null ? null : captureRequestMeta(ctx, request, http2);
        String acceptEncoding = (compressor != null && compressor.isAnyEnabled())
                ? request.headers().get(HttpHeaderNames.ACCEPT_ENCODING)
                : null;

        if (!request.decoderResult().isSuccess()) {
            request.release();
            sendPlainError(ctx, protocolVersion, HttpResponseStatus.BAD_REQUEST, "Malformed HTTP request", false, http2, headRequest, null, meta, h2Writer, null);
            return;
        }

        if (processForwarded == ProcessForwardedMode.REJECT) {
            String offendingHeader = findForwardedHeader(request.headers());
            if (offendingHeader != null) {
                request.release();
                sendPlainError(
                        ctx,
                        protocolVersion,
                        HttpResponseStatus.NOT_ACCEPTABLE,
                        "Server configuration does not allow processing of the " + offendingHeader + " header",
                        keepAlive,
                        http2,
                        headRequest,
                        null,
                        meta,
                        h2Writer,
                        null);
                return;
            }
        }
        else if (processForwarded == ProcessForwardedMode.IGNORE) {
            stripForwardedHeaders(request.headers());
        }

        ParsedRequestTarget target = parseRequestTarget(request.uri());
        String rawPath = target.rawPath();
        String rawQuery = target.rawQuery();

        if (!legacyUriCompliance && (hasDisallowedEncodedSlash(rawPath) || NettyHttpRequest.hasDisallowedPathSegments(rawPath))) {
            request.release();
            sendPlainError(ctx, protocolVersion, HttpResponseStatus.BAD_REQUEST, "Ambiguous URI path encoding", keepAlive, http2, headRequest, null, meta, h2Writer, null);
            return;
        }

        submit(workerExecutor,
                () -> {
                    markDispatched(meta);
                    executeHandler(ctx, request, rawPath, rawQuery, keepAlive, http2, headRequest, acceptEncoding, meta, h2Writer);
                },
                () -> handleRejected(ctx, request, protocolVersion, http2, headRequest, meta, h2Writer));
    }

    private void executeHandler(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            String rawPath,
            String rawQuery,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            Http2ResponseWriter h2Writer)
    {
        CompletableFuture<Void> cancellationFuture = requestCancellationEnabled ? registerCancellation(ctx, h2Writer) : null;
        NettyHttpRequest httpRequest = new NettyHttpRequest(
                ctx,
                request,
                rawPath,
                rawQuery,
                secure,
                http2,
                cancellationFuture,
                processForwarded);
        NettyHttpResponse httpResponse = new NettyHttpResponse(
                ctx,
                h2Writer,
                request.protocolVersion(),
                keepAlive,
                http2,
                headRequest,
                outputBufferSize,
                compressor,
                acceptEncoding);

        try {
            filterChain.handle(httpRequest, httpResponse);
            captureUser(meta, httpRequest.getUserPrincipal());

            if (httpResponse.isStreaming()) {
                finishStreamedResponse(httpResponse, meta, error -> settleCancellation(ctx, h2Writer, cancellationFuture, error));
            }
            else {
                FullHttpResponse fullResponse = httpResponse.toFullHttpResponse();
                finishAndWriteResponse(ctx, fullResponse, keepAlive, http2, headRequest, acceptEncoding, meta, h2Writer, error -> settleCancellation(ctx, h2Writer, cancellationFuture, error));
            }
        }
        catch (Throwable t) {
            if (httpResponse.isStreaming()) {
                abortStreamedResponse(httpResponse, t, meta, error -> settleCancellation(ctx, h2Writer, cancellationFuture, error != null ? error : t));
            }
            else {
                httpResponse.release();
                sendInternalError(ctx, request.protocolVersion(), t, keepAlive, http2, headRequest, acceptEncoding, meta, h2Writer, error -> settleCancellation(ctx, h2Writer, cancellationFuture, error != null ? error : t));
            }
        }
        finally {
            if (request.refCnt() > 0) {
                request.release();
            }
        }
    }

    public static HttpHandler buildFilterChain(List<HttpFilter> filters, HttpHandler terminal)
    {
        HttpHandler next = terminal;
        for (int i = filters.size() - 1; i >= 0; i--) {
            HttpFilter filter = filters.get(i);
            HttpHandler downstream = next;
            next = (req, resp) -> filter.filter(req, resp, downstream);
        }
        return next;
    }
}
