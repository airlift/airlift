package io.airlift.http.server.jetty;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.airlift.http.server.HttpRequest;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static java.util.Objects.requireNonNull;

public final class JettyHttpRequest
        implements HttpRequest
{
    private static final String SERVLET_X509_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";
    private static final String SERVLET_CIPHER_SUITE_ATTRIBUTE = "jakarta.servlet.request.cipher_suite";
    private static final String SERVLET_SSL_SESSION_ID_ATTRIBUTE = "jakarta.servlet.request.ssl_session_id";
    private static final String USER_PRINCIPAL_OVERRIDE_ATTRIBUTE = "io.airlift.http.server.jetty.userPrincipal";

    private final HttpServletRequest delegate;

    public JettyHttpRequest(HttpServletRequest delegate)
    {
        this.delegate = requireNonNull(delegate, "delegate is null");
    }

    public HttpServletRequest delegate()
    {
        return delegate;
    }

    @Override
    public String getMethod()
    {
        return delegate.getMethod();
    }

    @Override
    public String getPath()
    {
        String servletPath = delegate.getServletPath();
        String pathInfo = delegate.getPathInfo();
        if (pathInfo == null) {
            return servletPath != null && !servletPath.isEmpty() ? servletPath : "/";
        }
        return (servletPath != null ? servletPath : "") + pathInfo;
    }

    @Override
    @Nullable
    public String getQueryString()
    {
        return delegate.getQueryString();
    }

    @Override
    public String getRequestUri()
    {
        return delegate.getRequestURI();
    }

    @Override
    public String getScheme()
    {
        return delegate.getScheme();
    }

    @Override
    public String getProtocol()
    {
        return delegate.getProtocol();
    }

    @Override
    public String getServerName()
    {
        return delegate.getServerName();
    }

    @Override
    public int getServerPort()
    {
        return delegate.getServerPort();
    }

    @Override
    public String getRemoteAddr()
    {
        return delegate.getRemoteAddr();
    }

    @Override
    @Nullable
    public String getHeader(String name)
    {
        return delegate.getHeader(name);
    }

    @Override
    public List<String> getHeaders(String name)
    {
        Enumeration<String> headers = delegate.getHeaders(name);
        if (headers == null) {
            return ImmutableList.of();
        }
        return ImmutableList.copyOf(Collections.list(headers));
    }

    @Override
    public Set<String> getHeaderNames()
    {
        Enumeration<String> names = delegate.getHeaderNames();
        if (names == null) {
            return ImmutableSet.of();
        }
        return ImmutableSet.copyOf(Collections.list(names));
    }

    @Override
    @Nullable
    public String getContentType()
    {
        return delegate.getContentType();
    }

    @Override
    public long getContentLengthLong()
    {
        return delegate.getContentLengthLong();
    }

    @Override
    public InputStream getInputStream()
    {
        try {
            return delegate.getInputStream();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public BufferedReader getReader()
    {
        try {
            return delegate.getReader();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    @Nullable
    public Object getAttribute(String name)
    {
        Object value = delegate.getAttribute(name);
        if (value == null) {
            if (X509_CERTIFICATE_ATTRIBUTE.equals(name)) {
                return delegate.getAttribute(SERVLET_X509_ATTRIBUTE);
            }
            if (CIPHER_SUITE_ATTRIBUTE.equals(name)) {
                return delegate.getAttribute(SERVLET_CIPHER_SUITE_ATTRIBUTE);
            }
            if (SSL_SESSION_ID_ATTRIBUTE.equals(name)) {
                return delegate.getAttribute(SERVLET_SSL_SESSION_ID_ATTRIBUTE);
            }
        }
        return value;
    }

    @Override
    public void setAttribute(String name, @Nullable Object value)
    {
        if (value == null) {
            delegate.removeAttribute(name);
        }
        else {
            delegate.setAttribute(name, value);
        }
    }

    @Override
    public Map<String, Object> getAttributes()
    {
        ImmutableMap.Builder<String, Object> builder = ImmutableMap.builder();
        Enumeration<String> names = delegate.getAttributeNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                Object value = delegate.getAttribute(name);
                if (value != null) {
                    builder.put(name, value);
                }
            }
        }
        return builder.buildKeepingLast();
    }

    @Override
    @Nullable
    public Principal getUserPrincipal()
    {
        Object override = delegate.getAttribute(USER_PRINCIPAL_OVERRIDE_ATTRIBUTE);
        if (override instanceof Principal principal) {
            return principal;
        }
        return delegate.getUserPrincipal();
    }

    @Override
    public void setUserPrincipal(@Nullable Principal principal)
    {
        if (principal == null) {
            delegate.removeAttribute(USER_PRINCIPAL_OVERRIDE_ATTRIBUTE);
        }
        else {
            delegate.setAttribute(USER_PRINCIPAL_OVERRIDE_ATTRIBUTE, principal);
        }
    }

    @Override
    @Nullable
    public X509Certificate[] getClientCertificates()
    {
        Object attr = getAttribute(X509_CERTIFICATE_ATTRIBUTE);
        return attr instanceof X509Certificate[] certs ? certs : null;
    }

    @Override
    @Nullable
    public String getTlsCipherSuite()
    {
        Object attr = getAttribute(CIPHER_SUITE_ATTRIBUTE);
        return attr instanceof String cipher ? cipher : null;
    }

    @Override
    @Nullable
    public String getTlsSessionId()
    {
        Object attr = getAttribute(SSL_SESSION_ID_ATTRIBUTE);
        return attr instanceof String sessionId ? sessionId : null;
    }

    @Override
    @Nullable
    @SuppressWarnings("unchecked")
    public CompletableFuture<Void> getCancellationFuture()
    {
        Object attr = delegate.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE);
        return attr instanceof CompletableFuture<?> future ? (CompletableFuture<Void>) future : null;
    }
}
