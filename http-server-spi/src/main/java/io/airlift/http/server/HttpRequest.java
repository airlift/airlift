package io.airlift.http.server;

import jakarta.annotation.Nullable;

import java.io.BufferedReader;
import java.io.InputStream;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public interface HttpRequest
{
    String REQUEST_CANCELLATION_ATTRIBUTE = "io.airlift.request-cancellation";
    String X509_CERTIFICATE_ATTRIBUTE = "io.airlift.request.X509Certificate";
    String CIPHER_SUITE_ATTRIBUTE = "io.airlift.request.cipher_suite";
    String SSL_SESSION_ID_ATTRIBUTE = "io.airlift.request.ssl_session_id";

    String getMethod();

    String getPath();

    @Nullable
    String getQueryString();

    String getRequestUri();

    String getScheme();

    default boolean isSecure()
    {
        return "https".equalsIgnoreCase(getScheme());
    }

    default String getRequestUrl()
    {
        String scheme = getScheme();
        String host = getServerName();
        int port = getServerPort();
        StringBuilder sb = new StringBuilder(64);
        sb.append(scheme).append("://");
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            sb.append('[').append(host).append(']');
        }
        else {
            sb.append(host);
        }
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        if (!defaultPort && port > 0) {
            sb.append(':').append(port);
        }
        sb.append(getRequestUri());
        return sb.toString();
    }

    @Nullable
    default String getQueryParameter(String name)
    {
        String query = getQueryString();
        if (query == null || query.isEmpty()) {
            return null;
        }
        int start = 0;
        while (start <= query.length()) {
            int amp = query.indexOf('&', start);
            String pair = amp < 0 ? query.substring(start) : query.substring(start, amp);
            int eq = pair.indexOf('=');
            String key = PercentDecoder.decodeQueryComponent(eq < 0 ? pair : pair.substring(0, eq));
            if (name.equals(key)) {
                return eq < 0 ? "" : PercentDecoder.decodeQueryComponent(pair.substring(eq + 1));
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return null;
    }

    String getProtocol();

    String getServerName();

    int getServerPort();

    String getRemoteAddr();

    @Nullable
    String getHeader(String name);

    List<String> getHeaders(String name);

    Set<String> getHeaderNames();

    @Nullable
    String getContentType();

    long getContentLengthLong();

    InputStream getInputStream();

    BufferedReader getReader();

    @Nullable
    Object getAttribute(String name);

    void setAttribute(String name, @Nullable Object value);

    Map<String, Object> getAttributes();

    @Nullable
    Principal getUserPrincipal();

    void setUserPrincipal(@Nullable Principal principal);

    @Nullable
    X509Certificate[] getClientCertificates();

    @Nullable
    String getTlsCipherSuite();

    @Nullable
    String getTlsSessionId();

    @Nullable
    CompletableFuture<Void> getCancellationFuture();
}
