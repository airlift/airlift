package io.airlift.http.server.netty;

import com.google.common.net.HostAndPort;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.PercentDecoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AttributeKey;
import jakarta.annotation.Nullable;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

public final class NettyHttpRequest
        implements HttpRequest
{
    private static final AttributeKey<TlsChannelAttributes> TLS_CHANNEL_ATTRIBUTES =
            AttributeKey.valueOf("airlift.http.tlsChannelAttributes");
    private static final String NULL_CIPHER_SUITE = "SSL_NULL_WITH_NULL_NULL";

    private record TlsChannelAttributes(
            @Nullable String cipherSuite,
            @Nullable String sessionIdHex,
            @Nullable X509Certificate[] peerCertificates) {}

    private final String method;
    private final String rawPath;
    private final String normalizedPath;
    private final String queryString;
    private final String scheme;
    private final String protocol;
    private final String serverName;
    private final int serverPort;
    private final String remoteAddr;
    private final HttpHeaders headers;
    private final ByteBuf content;
    private final int contentLength;
    private final Map<String, Object> attributes = new HashMap<>(4);
    private final CompletableFuture<Void> cancellationFuture;
    private Principal userPrincipal;
    private InputStream inputStream;
    private BufferedReader reader;

    public NettyHttpRequest(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            String rawPath,
            String rawQuery,
            boolean secure,
            boolean http2,
            @Nullable CompletableFuture<Void> cancellationFuture,
            ProcessForwardedMode processForwarded)
    {
        this.method = request.method().name();
        this.rawPath = rawPath != null && !rawPath.isEmpty() ? rawPath : "/";
        this.normalizedPath = normalizePathInfo(this.rawPath);
        this.queryString = rawQuery;
        this.protocol = http2 ? "HTTP/2.0" : request.protocolVersion().text();
        this.headers = request.headers();
        this.content = request.content();
        this.contentLength = content.readableBytes();
        this.cancellationFuture = cancellationFuture;

        String effectiveScheme = secure ? "https" : "http";
        String hostHeader = headers.get(HttpHeaderNames.HOST);
        String effectiveHost = "localhost";
        int effectivePort = secure ? 443 : 80;
        Channel socketChannel = ctx.channel() instanceof Http2StreamChannel
                ? ctx.channel().parent()
                : ctx.channel();
        if (socketChannel != null && socketChannel.localAddress() instanceof InetSocketAddress local) {
            effectiveHost = local.getHostString();
            effectivePort = local.getPort();
        }
        if (hostHeader != null && !hostHeader.isEmpty()) {
            HostPort parsed = parseHostPort(hostHeader, secure ? 443 : 80);
            effectiveHost = parsed.host();
            effectivePort = parsed.port();
        }

        String effectiveRemote = "";
        if (socketChannel != null && socketChannel.remoteAddress() instanceof InetSocketAddress remote) {
            effectiveRemote = remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString();
        }

        if (processForwarded == ProcessForwardedMode.ACCEPT) {
            ForwardedHeaders forwarded = ForwardedHeaders.resolve(headers, secure, processForwarded);
            effectiveScheme = forwarded.scheme();
            if (forwarded.host() != null && !forwarded.host().isEmpty()) {
                HostPort parsed = parseHostPort(forwarded.host(), "https".equalsIgnoreCase(effectiveScheme) ? 443 : 80);
                effectiveHost = parsed.host();
                effectivePort = parsed.port();
            }
            if (forwarded.remoteAddr() != null && !forwarded.remoteAddr().isEmpty()) {
                effectiveRemote = forwarded.remoteAddr();
            }
        }

        this.scheme = effectiveScheme;
        this.serverName = effectiveHost;
        this.serverPort = effectivePort;
        this.remoteAddr = effectiveRemote;

        if (cancellationFuture != null) {
            attributes.put(REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }
        populateTlsAttributes(ctx, attributes::put);
    }

    public static void populateTlsAttributes(ChannelHandlerContext ctx, BiConsumer<String, Object> consumer)
    {
        Channel socketChannel = ctx.channel() instanceof Http2StreamChannel
                ? ctx.channel().parent()
                : ctx.channel();
        if (socketChannel == null) {
            return;
        }
        TlsChannelAttributes cached = socketChannel.attr(TLS_CHANNEL_ATTRIBUTES).get();
        if (cached == null) {
            SslHandler sslHandler = socketChannel.pipeline().get(SslHandler.class);
            if (sslHandler == null) {
                return;
            }
            SSLSession session = sslHandler.engine().getSession();
            if (session == null) {
                return;
            }
            String cipherSuite = session.getCipherSuite();
            byte[] sessionId = session.getId();
            String sessionIdHex = (sessionId != null && sessionId.length > 0)
                    ? HexFormat.of().formatHex(sessionId)
                    : null;
            X509Certificate[] peerCerts = null;
            try {
                Certificate[] certs = session.getPeerCertificates();
                if (certs != null && certs.length > 0) {
                    X509Certificate[] x509 = new X509Certificate[certs.length];
                    boolean allX509 = true;
                    for (int i = 0; i < certs.length; i++) {
                        if (certs[i] instanceof X509Certificate c) {
                            x509[i] = c;
                        }
                        else {
                            allX509 = false;
                            break;
                        }
                    }
                    if (allX509) {
                        peerCerts = x509;
                    }
                }
            }
            catch (SSLPeerUnverifiedException ignored) {
            }
            cached = new TlsChannelAttributes(cipherSuite, sessionIdHex, peerCerts);
            if (cipherSuite != null && !NULL_CIPHER_SUITE.equals(cipherSuite)) {
                socketChannel.attr(TLS_CHANNEL_ATTRIBUTES).set(cached);
            }
        }
        if (cached.cipherSuite() != null) {
            consumer.accept(CIPHER_SUITE_ATTRIBUTE, cached.cipherSuite());
        }
        if (cached.sessionIdHex() != null) {
            consumer.accept(SSL_SESSION_ID_ATTRIBUTE, cached.sessionIdHex());
        }
        if (cached.peerCertificates() != null) {
            consumer.accept(X509_CERTIFICATE_ATTRIBUTE, cached.peerCertificates().clone());
        }
    }

    @Override
    public String getMethod()
    {
        return method;
    }

    @Override
    public String getPath()
    {
        return normalizedPath;
    }

    @Override
    public String getQueryString()
    {
        return queryString;
    }

    @Override
    public String getRequestUri()
    {
        return rawPath;
    }

    @Override
    public String getScheme()
    {
        return scheme;
    }

    @Override
    public String getProtocol()
    {
        return protocol;
    }

    @Override
    public String getServerName()
    {
        return serverName;
    }

    @Override
    public int getServerPort()
    {
        return serverPort;
    }

    @Override
    public String getRemoteAddr()
    {
        return remoteAddr;
    }

    @Override
    public String getHeader(String name)
    {
        return headers.get(name);
    }

    @Override
    public List<String> getHeaders(String name)
    {
        return headers.getAll(name);
    }

    @Override
    public Set<String> getHeaderNames()
    {
        return headers.names();
    }

    @Override
    public String getContentType()
    {
        return headers.get(HttpHeaderNames.CONTENT_TYPE);
    }

    @Override
    public long getContentLengthLong()
    {
        String cl = headers.get(HttpHeaderNames.CONTENT_LENGTH);
        if (cl != null) {
            try {
                return Long.parseLong(cl.trim());
            }
            catch (NumberFormatException ignored) {
            }
        }
        return contentLength;
    }

    @Override
    public InputStream getInputStream()
    {
        if (inputStream == null) {
            inputStream = new ByteBufInputStream(content.duplicate());
        }
        return inputStream;
    }

    @Override
    public BufferedReader getReader()
    {
        if (reader == null) {
            reader = new BufferedReader(new InputStreamReader(getInputStream(), extractCharset(getContentType())));
        }
        return reader;
    }

    @Override
    public Object getAttribute(String name)
    {
        Object value = attributes.get(name);
        if (value == null) {
            return switch (name) {
                case "jakarta.servlet.request.X509Certificate" -> attributes.get(X509_CERTIFICATE_ATTRIBUTE);
                case "jakarta.servlet.request.cipher_suite" -> attributes.get(CIPHER_SUITE_ATTRIBUTE);
                case "jakarta.servlet.request.ssl_session_id" -> attributes.get(SSL_SESSION_ID_ATTRIBUTE);
                default -> null;
            };
        }
        return value;
    }

    @Override
    public void setAttribute(String name, @Nullable Object value)
    {
        if (value == null) {
            attributes.remove(name);
        }
        else {
            attributes.put(name, value);
        }
    }

    @Override
    public Map<String, Object> getAttributes()
    {
        return Collections.unmodifiableMap(attributes);
    }

    @Override
    public Principal getUserPrincipal()
    {
        return userPrincipal;
    }

    @Override
    public void setUserPrincipal(@Nullable Principal principal)
    {
        this.userPrincipal = principal;
    }

    @Override
    public X509Certificate[] getClientCertificates()
    {
        return attributes.get(X509_CERTIFICATE_ATTRIBUTE) instanceof X509Certificate[] certs ? certs : null;
    }

    @Override
    public String getTlsCipherSuite()
    {
        return attributes.get(CIPHER_SUITE_ATTRIBUTE) instanceof String s ? s : null;
    }

    @Override
    public String getTlsSessionId()
    {
        return attributes.get(SSL_SESSION_ID_ATTRIBUTE) instanceof String s ? s : null;
    }

    @Override
    public CompletableFuture<Void> getCancellationFuture()
    {
        return cancellationFuture;
    }

    public static boolean hasDisallowedPathSegments(String rawPath)
    {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String decoded = PercentDecoder.decodePercent(rawPath);
        if (decoded.indexOf('\\') >= 0 || decoded.indexOf('\0') >= 0) {
            return true;
        }
        if (decoded.equals(".") || decoded.equals("..")) {
            return true;
        }
        for (String segment : decoded.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    public static String normalizePathInfo(String rawPath)
    {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String decoded = PercentDecoder.decodePercent(rawPath);
        if (decoded.indexOf('\\') >= 0 || decoded.indexOf('\0') >= 0) {
            return null;
        }
        if (!decoded.contains("/.") && !decoded.equals(".") && !decoded.equals("..")) {
            return decoded;
        }
        Deque<String> stack = new ArrayDeque<>();
        boolean trailingSlash = decoded.endsWith("/");
        for (String segment : decoded.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (stack.isEmpty()) {
                    return null;
                }
                stack.removeLast();
            }
            else {
                stack.addLast(segment);
            }
        }
        if (stack.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) {
            sb.append('/').append(seg);
        }
        if (trailingSlash) {
            sb.append('/');
        }
        return sb.toString();
    }

    private static Charset extractCharset(String contentType)
    {
        if (contentType == null) {
            return StandardCharsets.UTF_8;
        }
        return HttpUtil.getCharset(contentType, StandardCharsets.UTF_8);
    }

    private record HostPort(String host, int port) {}

    private static HostPort parseHostPort(String hostHeader, int defaultPort)
    {
        try {
            HostAndPort parsed = HostAndPort.fromString(hostHeader).withDefaultPort(defaultPort);
            String host = parsed.getHost();
            if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
                host = "[" + host + "]";
            }
            return new HostPort(host, parsed.getPort());
        }
        catch (IllegalArgumentException ignored) {
            return new HostPort(hostHeader, defaultPort);
        }
    }
}
