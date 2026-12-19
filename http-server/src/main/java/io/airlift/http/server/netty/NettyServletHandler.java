package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.servlet.NettyFilterChain;
import io.airlift.http.server.netty.servlet.NettyHttpServletRequest;
import io.airlift.http.server.netty.servlet.NettyHttpServletResponse;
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

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

@Sharable
public final class NettyServletHandler
        extends NettyRequestChannelHandler
{
    public NettyServletHandler(NettyHandlerConfig config)
    {
        super(config);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request)
    {
        boolean http2 = ctx.channel() instanceof Http2StreamChannel;
        if (!tryBeginRequest()) {
            rejectDuringShutdown(ctx, request, http2);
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
            sendPlainError(ctx, protocolVersion, HttpResponseStatus.BAD_REQUEST, "Malformed HTTP request", false, http2, headRequest, null, meta, null);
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

        if (!legacyUriCompliance && hasDisallowedEncodedSlash(rawPath)) {
            request.release();
            sendPlainError(ctx, protocolVersion, HttpResponseStatus.BAD_REQUEST, "Ambiguous URI path encoding", keepAlive, http2, headRequest, null, meta, null);
            return;
        }

        submit(workerExecutor,
                () -> {
                    markDispatched(meta);
                    executeServlet(ctx, request, rawPath, rawQuery, keepAlive, http2, headRequest, acceptEncoding, meta);
                },
                () -> handleRejected(ctx, request, protocolVersion, http2, headRequest, meta));
    }

    private void executeServlet(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            String rawPath,
            String rawQuery,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta)
    {
        CompletableFuture<Void> cancellationFuture = requestCancellationEnabled ? registerCancellation(ctx) : null;
        NettyHttpServletRequest servletRequest = new NettyHttpServletRequest(
                ctx,
                request,
                rawPath,
                rawQuery,
                secure,
                http2,
                cancellationFuture,
                processForwarded,
                servletContext);
        NettyHttpServletResponse servletResponse = new NettyHttpServletResponse(
                ctx,
                request.protocolVersion(),
                keepAlive,
                http2,
                headRequest,
                outputBufferSize,
                maxResponseHeaderSize);
        try {
            if (!servletFilters.isEmpty()) {
                NettyFilterChain chain = new NettyFilterChain(servletFilters, (req, resp) -> {
                    if (fallbackServlet.isPresent()) {
                        fallbackServlet.orElseThrow().service(req, resp);
                    }
                    else {
                        servletResponse.setStatus(HttpResponseStatus.NOT_FOUND.code());
                    }
                });
                chain.doFilter(servletRequest, servletResponse);
            }
            else if (fallbackServlet.isPresent()) {
                fallbackServlet.orElseThrow().service(servletRequest, servletResponse);
            }
            else {
                servletResponse.setStatus(HttpResponseStatus.NOT_FOUND.code());
            }

            captureUser(meta, servletRequest.getUserPrincipal());
            Consumer<Throwable> settleCancel = err -> settleCancellation(ctx, cancellationFuture, err);
            if (servletResponse.isStreamed()) {
                finishStreamedResponse(servletResponse, meta, settleCancel);
            }
            else {
                FullHttpResponse nettyResponse = servletResponse.toFullHttpResponse(request.protocolVersion(), keepAlive, http2, false);
                finishAndWriteResponse(ctx, nettyResponse, keepAlive, http2, headRequest, acceptEncoding, meta, settleCancel);
            }
        }
        catch (Throwable t) {
            captureUser(meta, servletRequest.getUserPrincipal());
            Consumer<Throwable> settleCancel = err -> settleCancellation(ctx, cancellationFuture, err);
            if (servletResponse.isStreamed()) {
                finishStreamedResponse(servletResponse, meta, settleCancel);
            }
            else {
                servletResponse.release();
                sendServletInternalError(ctx, request.protocolVersion(), t, keepAlive, http2, headRequest, acceptEncoding, meta, settleCancel);
            }
        }
        finally {
            servletResponse.release();
            if (request.refCnt() > 0) {
                request.release();
            }
        }
    }
}
