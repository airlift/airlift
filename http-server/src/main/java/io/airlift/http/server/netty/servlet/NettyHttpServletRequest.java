package io.airlift.http.server.netty.servlet;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.ForwardedHeaders;
import io.airlift.http.server.netty.HttpDateFormatter;
import io.airlift.http.server.netty.PercentDecoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.SslHandler;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ReadListener;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.security.Principal;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static java.util.Objects.requireNonNull;

public final class NettyHttpServletRequest
        extends HttpServletRequestWrapper
{
    public static final String REQUEST_CANCELLATION_ATTRIBUTE = "io.airlift.request-cancellation";
    public static final String X509_CERTIFICATE_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";
    public static final String CIPHER_SUITE_ATTRIBUTE = "jakarta.servlet.request.cipher_suite";
    public static final String SSL_SESSION_ID_ATTRIBUTE = "jakarta.servlet.request.ssl_session_id";
    private static final AtomicLong REQUEST_IDS = new AtomicLong();

    private static final HttpServletRequest UNSUPPORTED_DELEGATE = (HttpServletRequest) Proxy.newProxyInstance(
            NettyHttpServletRequest.class.getClassLoader(),
            new Class<?>[] {HttpServletRequest.class},
            (_, method, _) -> {
                throw new UnsupportedOperationException("HttpServletRequest." + method.getName() + " is not supported");
            });

    private final ChannelHandlerContext ctx;
    private final FullHttpRequest nettyRequest;
    private final String rawPath;
    private final String rawQuery;
    private final String effectiveScheme;
    private final boolean effectiveSecure;
    private final String effectiveHostHeader;
    private final String effectiveRemoteAddr;
    private final boolean http2;
    private final String requestId;
    private final ServletContext servletContext;
    private final Map<String, Object> attributes = new HashMap<>(4);

    private Charset characterEncoding;
    private Map<String, String[]> cachedParameters;
    private Cookie[] cachedCookies;
    private List<Locale> cachedLocales;
    private ServletInputStream inputStream;
    private BufferedReader reader;
    private Principal userPrincipal;
    private String authType;

    public NettyHttpServletRequest(
            ChannelHandlerContext ctx,
            FullHttpRequest nettyRequest,
            String rawPath,
            String rawQuery,
            boolean secure,
            boolean http2,
            CompletableFuture<Void> cancellationFuture,
            ProcessForwardedMode processForwarded,
            ServletContext servletContext)
    {
        super(UNSUPPORTED_DELEGATE);
        this.ctx = requireNonNull(ctx, "ctx is null");
        this.nettyRequest = requireNonNull(nettyRequest, "nettyRequest is null");
        this.rawPath = requireNonNull(rawPath, "rawPath is null");
        this.rawQuery = rawQuery;
        this.http2 = http2;
        this.requestId = Long.toString(REQUEST_IDS.incrementAndGet());
        this.servletContext = servletContext != null ? servletContext : NettyServletContext.create("netty");
        this.characterEncoding = parseCharsetFromContentType(nettyRequest.headers().get(HttpHeaderNames.CONTENT_TYPE));

        ForwardedHeaders forwarded = ForwardedHeaders.resolve(nettyRequest.headers(), secure, processForwarded);
        this.effectiveScheme = forwarded.scheme();
        this.effectiveSecure = forwarded.secure();
        this.effectiveHostHeader = forwarded.host();
        this.effectiveRemoteAddr = forwarded.remoteAddr();

        if (cancellationFuture != null) {
            attributes.put(REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }
        populateTlsAttributes(ctx, attributes::put);
    }

    public static void populateTlsAttributes(ChannelHandlerContext ctx, BiConsumer<String, Object> target)
    {
        Channel channel = ctx.channel() instanceof Http2StreamChannel ? ctx.channel().parent() : ctx.channel();
        if (channel == null) {
            return;
        }
        SslHandler sslHandler = channel.pipeline().get(SslHandler.class);
        if (sslHandler == null) {
            return;
        }
        SSLSession session = sslHandler.engine().getSession();
        if (session == null) {
            return;
        }
        String cipherSuite = session.getCipherSuite();
        if (cipherSuite != null) {
            target.accept(CIPHER_SUITE_ATTRIBUTE, cipherSuite);
        }
        byte[] sessionId = session.getId();
        if (sessionId != null && sessionId.length > 0) {
            target.accept(SSL_SESSION_ID_ATTRIBUTE, HexFormat.of().formatHex(sessionId));
        }
        try {
            Certificate[] peerCerts = session.getPeerCertificates();
            if (peerCerts != null && peerCerts.length > 0) {
                List<X509Certificate> x509List = new ArrayList<>(peerCerts.length);
                for (Certificate cert : peerCerts) {
                    if (cert instanceof X509Certificate x509) {
                        x509List.add(x509);
                    }
                }
                if (!x509List.isEmpty()) {
                    target.accept(X509_CERTIFICATE_ATTRIBUTE, x509List.toArray(new X509Certificate[0]));
                }
            }
        }
        catch (SSLPeerUnverifiedException ignored) {
            // No client certificate presented
        }
    }

    public static String normalizePathInfo(String path)
    {
        if (path == null) {
            return null;
        }
        String decoded = PercentDecoder.decodePercent(path);
        if (decoded.indexOf('\0') >= 0 || decoded.indexOf('\\') >= 0) {
            return null;
        }
        boolean trailingSlash = decoded.length() > 1 && decoded.endsWith("/");
        Deque<String> stack = new ArrayDeque<>();
        int start = 0;
        int len = decoded.length();
        while (start < len) {
            int slash = decoded.indexOf('/', start);
            String segment = slash < 0 ? decoded.substring(start) : decoded.substring(start, slash);
            start = slash < 0 ? len : slash + 1;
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
        StringBuilder normalized = new StringBuilder(decoded.length());
        for (String segment : stack) {
            normalized.append('/').append(segment);
        }
        if (trailingSlash) {
            normalized.append('/');
        }
        return normalized.toString();
    }

    public void setUserPrincipal(Principal userPrincipal, String authType)
    {
        this.userPrincipal = userPrincipal;
        this.authType = authType;
    }

    public HttpHeaders getNettyHeaders()
    {
        return nettyRequest.headers();
    }

    @Override
    public String getAuthType()
    {
        return authType;
    }

    @Override
    public Cookie[] getCookies()
    {
        if (cachedCookies == null) {
            List<String> cookieHeaders = nettyRequest.headers().getAll(HttpHeaderNames.COOKIE);
            if (cookieHeaders == null || cookieHeaders.isEmpty()) {
                return null;
            }
            List<Cookie> cookies = new ArrayList<>();
            for (String header : cookieHeaders) {
                for (io.netty.handler.codec.http.cookie.Cookie decoded : ServerCookieDecoder.STRICT.decode(header)) {
                    cookies.add(new Cookie(decoded.name(), decoded.value()));
                }
            }
            cachedCookies = cookies.isEmpty() ? null : cookies.toArray(new Cookie[0]);
        }
        return cachedCookies;
    }

    @Override
    public long getDateHeader(String name)
    {
        String value = getHeader(name);
        return value == null ? -1L : HttpDateFormatter.parse(value).getTime();
    }

    @Override
    public String getHeader(String name)
    {
        return nettyRequest.headers().get(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name)
    {
        List<String> values = nettyRequest.headers().getAll(name);
        return Collections.enumeration(values == null ? List.of() : values);
    }

    @Override
    public Enumeration<String> getHeaderNames()
    {
        return Collections.enumeration(nettyRequest.headers().names());
    }

    @Override
    public int getIntHeader(String name)
    {
        String value = getHeader(name);
        return value == null ? -1 : Integer.parseInt(value.trim());
    }

    @Override
    public String getMethod()
    {
        return nettyRequest.method().name();
    }

    @Override
    public String getPathInfo()
    {
        return normalizePathInfo(rawPath);
    }

    @Override
    public String getPathTranslated()
    {
        return null;
    }

    @Override
    public String getContextPath()
    {
        return "";
    }

    @Override
    public String getQueryString()
    {
        return rawQuery;
    }

    @Override
    public String getRemoteUser()
    {
        return userPrincipal == null ? null : userPrincipal.getName();
    }

    @Override
    public boolean isUserInRole(String role)
    {
        return false;
    }

    @Override
    public Principal getUserPrincipal()
    {
        return userPrincipal;
    }

    @Override
    public String getRequestURI()
    {
        return rawPath;
    }

    @Override
    public StringBuffer getRequestURL()
    {
        StringBuilder sb = new StringBuilder(64);
        String scheme = getScheme();
        sb.append(scheme).append("://").append(getServerName());
        int port = getServerPort();
        boolean isDefaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        if (port > 0 && !isDefaultPort) {
            sb.append(':').append(port);
        }
        sb.append(rawPath);
        return new StringBuffer((CharSequence) sb);
    }

    @Override
    public String getServletPath()
    {
        return "";
    }

    @Override
    public HttpSession getSession(boolean create)
    {
        return null;
    }

    @Override
    public HttpSession getSession()
    {
        return null;
    }

    @Override
    public Object getAttribute(String name)
    {
        return attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames()
    {
        return Collections.enumeration(attributes.keySet());
    }

    @Override
    public void setAttribute(String name, Object o)
    {
        if (o == null) {
            attributes.remove(name);
        }
        else {
            attributes.put(name, o);
        }
    }

    @Override
    public void removeAttribute(String name)
    {
        attributes.remove(name);
    }

    @Override
    public String getCharacterEncoding()
    {
        return characterEncoding.name();
    }

    @Override
    public void setCharacterEncoding(Charset encoding)
    {
        if (encoding != null) {
            setCharacterEncoding(encoding.name());
        }
    }

    @Override
    public void setCharacterEncoding(String env)
    {
        if (reader == null && inputStream == null && env != null) {
            this.characterEncoding = Charset.forName(env);
        }
    }

    @Override
    public int getContentLength()
    {
        long length = getContentLengthLong();
        return length > Integer.MAX_VALUE ? -1 : (int) length;
    }

    @Override
    public long getContentLengthLong()
    {
        String value = nettyRequest.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (value != null) {
            try {
                return Long.parseLong(value.trim());
            }
            catch (NumberFormatException ignored) {
            }
        }
        return nettyRequest.content().readableBytes();
    }

    @Override
    public String getContentType()
    {
        return nettyRequest.headers().get(HttpHeaderNames.CONTENT_TYPE);
    }

    @Override
    public ServletInputStream getInputStream()
    {
        if (inputStream == null) {
            inputStream = new ByteBufServletInputStream(nettyRequest.content());
        }
        return inputStream;
    }

    @Override
    public BufferedReader getReader()
    {
        if (reader == null) {
            reader = new BufferedReader(new InputStreamReader(getInputStream(), characterEncoding));
        }
        return reader;
    }

    @Override
    public String getParameter(String name)
    {
        String[] values = getParameterMap().get(name);
        return (values == null || values.length == 0) ? null : values[0];
    }

    @Override
    public Enumeration<String> getParameterNames()
    {
        return Collections.enumeration(getParameterMap().keySet());
    }

    @Override
    public String[] getParameterValues(String name)
    {
        return getParameterMap().get(name);
    }

    @Override
    public Map<String, String[]> getParameterMap()
    {
        if (cachedParameters == null) {
            Map<String, List<String>> decoded = new LinkedHashMap<>();
            if (rawQuery != null && !rawQuery.isEmpty()) {
                QueryStringDecoder decoder = new QueryStringDecoder("?" + rawQuery, characterEncoding);
                decoder.parameters().forEach((k, v) -> decoded.computeIfAbsent(k, _ -> new ArrayList<>()).addAll(v));
            }
            if (isFormUrlEncoded(getContentType()) && nettyRequest.content().isReadable()) {
                String formBody = nettyRequest.content().toString(characterEncoding);
                QueryStringDecoder formDecoder = new QueryStringDecoder("?" + formBody, characterEncoding);
                formDecoder.parameters().forEach((k, v) -> decoded.computeIfAbsent(k, _ -> new ArrayList<>()).addAll(v));
            }
            Map<String, String[]> map = new LinkedHashMap<>(decoded.size());
            decoded.forEach((k, v) -> map.put(k, v.toArray(new String[0])));
            cachedParameters = Collections.unmodifiableMap(map);
        }
        return cachedParameters;
    }

    @Override
    public String getProtocol()
    {
        return http2 ? "HTTP/2.0" : nettyRequest.protocolVersion().text();
    }

    @Override
    public String getScheme()
    {
        return effectiveScheme;
    }

    @Override
    public String getServerName()
    {
        String host = effectiveHostHeader;
        if (host != null && !host.isBlank()) {
            int colon = host.lastIndexOf(':');
            return (colon > 0 && !host.endsWith("]")) ? host.substring(0, colon) : host;
        }
        return localAddress().getHostString();
    }

    @Override
    public int getServerPort()
    {
        String host = effectiveHostHeader;
        if (host != null && !host.isBlank()) {
            int colon = host.lastIndexOf(':');
            if (colon > 0 && !host.endsWith("]")) {
                try {
                    return Integer.parseInt(host.substring(colon + 1));
                }
                catch (NumberFormatException ignored) {
                }
            }
            return effectiveSecure ? 443 : 80;
        }
        return localAddress().getPort();
    }

    @Override
    public String getRemoteAddr()
    {
        return effectiveRemoteAddr != null ? effectiveRemoteAddr : remoteAddress().getAddress().getHostAddress();
    }

    @Override
    public String getRemoteHost()
    {
        return effectiveRemoteAddr != null ? effectiveRemoteAddr : remoteAddress().getHostString();
    }

    @Override
    public int getRemotePort()
    {
        return remoteAddress().getPort();
    }

    @Override
    public String getLocalName()
    {
        return localAddress().getHostString();
    }

    @Override
    public String getLocalAddr()
    {
        return localAddress().getAddress().getHostAddress();
    }

    @Override
    public int getLocalPort()
    {
        return localAddress().getPort();
    }

    @Override
    public Locale getLocale()
    {
        return parseAcceptedLocales().getFirst();
    }

    @Override
    public Enumeration<Locale> getLocales()
    {
        return Collections.enumeration(parseAcceptedLocales());
    }

    @Override
    public boolean isSecure()
    {
        return effectiveSecure;
    }

    @Override
    public RequestDispatcher getRequestDispatcher(String path)
    {
        return null;
    }

    @Override
    public ServletContext getServletContext()
    {
        return servletContext;
    }

    @Override
    public boolean isAsyncStarted()
    {
        return false;
    }

    @Override
    public boolean isAsyncSupported()
    {
        return false;
    }

    @Override
    public DispatcherType getDispatcherType()
    {
        return DispatcherType.REQUEST;
    }

    @Override
    public String getRequestId()
    {
        return requestId;
    }

    @Override
    public String getProtocolRequestId()
    {
        if (ctx.channel() instanceof Http2StreamChannel streamChannel && streamChannel.stream() != null) {
            return Integer.toString(streamChannel.stream().id());
        }
        return "";
    }

    private List<Locale> parseAcceptedLocales()
    {
        if (cachedLocales == null) {
            List<String> headers = nettyRequest.headers().getAll(HttpHeaderNames.ACCEPT_LANGUAGE);
            if (headers == null || headers.isEmpty()) {
                cachedLocales = List.of(Locale.getDefault());
            }
            else {
                try {
                    List<Locale.LanguageRange> ranges = Locale.LanguageRange.parse(String.join(", ", headers));
                    List<Locale> result = new ArrayList<>(ranges.size());
                    for (Locale.LanguageRange range : ranges) {
                        if (range.getWeight() > 0.0 && !"*".equals(range.getRange())) {
                            Locale loc = Locale.forLanguageTag(range.getRange());
                            if (!loc.getLanguage().isEmpty()) {
                                result.add(loc);
                            }
                        }
                    }
                    cachedLocales = result.isEmpty() ? List.of(Locale.getDefault()) : List.copyOf(result);
                }
                catch (IllegalArgumentException ignored) {
                    cachedLocales = List.of(Locale.getDefault());
                }
            }
        }
        return cachedLocales;
    }

    private static Charset parseCharsetFromContentType(String contentType)
    {
        if (contentType == null || contentType.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        int semi = contentType.indexOf(';');
        if (semi < 0) {
            return StandardCharsets.UTF_8;
        }
        for (String param : contentType.substring(semi + 1).split(";")) {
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
                        return StandardCharsets.UTF_8;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static boolean isFormUrlEncoded(String contentType)
    {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        int semi = contentType.indexOf(';');
        String mediaType = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
        return "application/x-www-form-urlencoded".equalsIgnoreCase(mediaType);
    }

    private InetSocketAddress remoteAddress()
    {
        Channel channel = ctx.channel() instanceof Http2StreamChannel ? ctx.channel().parent() : ctx.channel();
        return (InetSocketAddress) channel.remoteAddress();
    }

    private InetSocketAddress localAddress()
    {
        Channel channel = ctx.channel() instanceof Http2StreamChannel ? ctx.channel().parent() : ctx.channel();
        return (InetSocketAddress) channel.localAddress();
    }

    private static final class ByteBufServletInputStream
            extends ServletInputStream
    {
        private final ByteBuf buffer;
        private final ByteBufInputStream delegate;

        ByteBufServletInputStream(ByteBuf buffer)
        {
            this.buffer = buffer;
            this.delegate = new ByteBufInputStream(buffer, false);
        }

        @Override
        public boolean isFinished()
        {
            return !buffer.isReadable();
        }

        @Override
        public boolean isReady()
        {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener)
        {
            throw new UnsupportedOperationException("Non-blocking Servlet ReadListener is not supported");
        }

        @Override
        public int read()
                throws IOException
        {
            return delegate.read();
        }

        @Override
        public int read(byte[] b, int off, int len)
                throws IOException
        {
            return delegate.read(b, off, len);
        }
    }
}
