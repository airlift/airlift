package io.airlift.jaxrs.netty.context;

import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.core.Variant;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

public final class NettyContainerRequestContext
        implements ContainerRequestContext, Request
{
    private final NettyHttpHeaders headers;
    private final ByteBuf body;
    private final LiveUriInfo liveUriInfo;
    private String method;
    private SecurityContext securityContext;
    private InputStream entityStream;
    private boolean entityStreamReplaced;
    private Map<String, List<String>> cachedFormParams;
    private Map<String, Object> properties;
    private Response abortedResponse;
    private HttpServletRequest servletRequest;
    private HttpServletResponse servletResponse;
    private ResourceMethodInvoker matchedInvoker;

    public NettyContainerRequestContext(
            String method,
            UriInfo uriInfo,
            NettyHttpHeaders headers,
            ByteBuf body,
            SecurityContext securityContext)
    {
        this.method = requireNonNull(method, "method is null");
        this.liveUriInfo = new LiveUriInfo(requireNonNull(uriInfo, "uriInfo is null"));
        this.headers = requireNonNull(headers, "headers is null");
        this.body = requireNonNull(body, "body is null");
        this.securityContext = requireNonNull(securityContext, "securityContext is null");
    }

    public void setUriInfo(UriInfo uriInfo)
    {
        this.liveUriInfo.setDelegate(requireNonNull(uriInfo, "uriInfo is null"));
    }

    public Response getAbortedResponse()
    {
        return abortedResponse;
    }

    public boolean isAborted()
    {
        return abortedResponse != null;
    }

    public ByteBuf getBody()
    {
        return body;
    }

    public boolean isEntityStreamReplaced()
    {
        return entityStreamReplaced;
    }

    public byte[] readEntityBytes()
            throws IOException
    {
        if (entityStreamReplaced) {
            return entityStream.readAllBytes();
        }
        return ByteBufUtil.getBytes(body);
    }

    public Map<String, List<String>> getDecodedFormParams()
            throws IOException
    {
        if (cachedFormParams == null) {
            String bodyStr;
            if (entityStreamReplaced) {
                bodyStr = new String(entityStream.readAllBytes(), StandardCharsets.UTF_8);
            }
            else {
                bodyStr = body.toString(StandardCharsets.UTF_8);
            }
            if (bodyStr.isEmpty()) {
                cachedFormParams = Map.of();
            }
            else {
                QueryStringDecoder decoder = new QueryStringDecoder("?" + bodyStr, StandardCharsets.UTF_8);
                cachedFormParams = decoder.parameters();
            }
        }
        return cachedFormParams;
    }

    public NettyHttpHeaders getNettyHttpHeaders()
    {
        return headers;
    }

    public HttpServletRequest getServletRequest()
    {
        return servletRequest;
    }

    public void setServletRequest(HttpServletRequest servletRequest)
    {
        this.servletRequest = servletRequest;
        if (servletRequest != null && properties != null && !properties.isEmpty()) {
            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                if (servletRequest.getAttribute(entry.getKey()) == null) {
                    servletRequest.setAttribute(entry.getKey(), entry.getValue());
                }
            }
            properties.clear();
        }
    }

    public HttpServletResponse getServletResponse()
    {
        return servletResponse;
    }

    public void setServletResponse(HttpServletResponse servletResponse)
    {
        this.servletResponse = servletResponse;
    }

    public ResourceMethodInvoker getMatchedInvoker()
    {
        return matchedInvoker;
    }

    public void setMatchedInvoker(ResourceMethodInvoker matchedInvoker)
    {
        this.matchedInvoker = matchedInvoker;
    }

    @Override
    public Object getProperty(String name)
    {
        if (servletRequest != null) {
            return servletRequest.getAttribute(name);
        }
        return properties != null ? properties.get(name) : null;
    }

    @Override
    public Collection<String> getPropertyNames()
    {
        if (servletRequest != null) {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            var attrs = servletRequest.getAttributeNames();
            while (attrs.hasMoreElements()) {
                names.add(attrs.nextElement());
            }
            return Collections.unmodifiableCollection(names);
        }
        return properties == null ? List.of() : Collections.unmodifiableCollection(new ArrayList<>(properties.keySet()));
    }

    public Map<String, Object> getPropertiesMap()
    {
        if (servletRequest != null) {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            var attrs = servletRequest.getAttributeNames();
            while (attrs.hasMoreElements()) {
                String name = attrs.nextElement();
                snapshot.put(name, servletRequest.getAttribute(name));
            }
            return Collections.unmodifiableMap(snapshot);
        }
        return properties == null ? Map.of() : Collections.unmodifiableMap(properties);
    }

    @Override
    public void setProperty(String name, Object object)
    {
        if (servletRequest != null) {
            if (object == null) {
                servletRequest.removeAttribute(name);
            }
            else {
                servletRequest.setAttribute(name, object);
            }
            return;
        }
        if (properties == null) {
            properties = new HashMap<>(4);
        }
        if (object == null) {
            properties.remove(name);
        }
        else {
            properties.put(name, object);
        }
    }

    @Override
    public void removeProperty(String name)
    {
        if (servletRequest != null) {
            servletRequest.removeAttribute(name);
            return;
        }
        if (properties != null) {
            properties.remove(name);
        }
    }

    @Override
    public UriInfo getUriInfo()
    {
        return liveUriInfo;
    }

    @Override
    public void setRequestUri(URI requestUri)
    {
        requireNonNull(requestUri, "requestUri is null");
        URI base = liveUriInfo.getBaseUri();
        setRequestUri(base, requestUri);
    }

    @Override
    public void setRequestUri(URI baseUri, URI requestUri)
    {
        requireNonNull(baseUri, "baseUri is null");
        requireNonNull(requestUri, "requestUri is null");
        URI resolved = requestUri.isAbsolute() ? requestUri : baseUri.resolve(requestUri);
        String fullPath = resolved.getRawPath() == null ? "/" : resolved.getRawPath();
        String basePath = baseUri.getRawPath();
        String appPath = fullPath;
        if (basePath != null && !basePath.isEmpty() && !"/".equals(basePath)) {
            String normalizedBase = basePath.endsWith("/") ? basePath.substring(0, basePath.length() - 1) : basePath;
            if (fullPath.equals(normalizedBase)) {
                appPath = "/";
            }
            else if (fullPath.startsWith(normalizedBase + "/")) {
                appPath = fullPath.substring(normalizedBase.length());
            }
        }
        if (!appPath.startsWith("/")) {
            appPath = "/" + appPath;
        }
        this.liveUriInfo.setDelegate(new NettyUriInfo(baseUri, appPath, resolved.getRawQuery(), Map.of(), null, null));
    }

    @Override
    public Request getRequest()
    {
        return this;
    }

    @Override
    public Variant selectVariant(List<Variant> variants)
    {
        throw new UnsupportedOperationException("Request.selectVariant is not supported");
    }

    @Override
    public Response.ResponseBuilder evaluatePreconditions(EntityTag eTag)
    {
        requireNonNull(eTag, "eTag is null");
        // RFC 9110 §13.2.2 Step 1: Evaluate If-Match first (strong comparison)
        String ifMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_MATCH);
        if (ifMatch != null && !matchesAnyTag(ifMatch, eTag, true)) {
            return Response.status(Response.Status.PRECONDITION_FAILED).tag(eTag);
        }
        // RFC 9110 §13.2.2 Step 3: Evaluate If-None-Match (weak comparison)
        String ifNoneMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null && matchesAnyTag(ifNoneMatch, eTag, false)) {
            return "GET".equals(method) || "HEAD".equals(method)
                    ? Response.notModified(eTag)
                    : Response.status(Response.Status.PRECONDITION_FAILED).tag(eTag);
        }
        return null;
    }

    @Override
    public Response.ResponseBuilder evaluatePreconditions(Date lastModified)
    {
        requireNonNull(lastModified, "lastModified is null");
        return evaluateDatePreconditions(lastModified, false, false);
    }

    @Override
    public Response.ResponseBuilder evaluatePreconditions(Date lastModified, EntityTag eTag)
    {
        requireNonNull(lastModified, "lastModified is null");
        requireNonNull(eTag, "eTag is null");
        // RFC 9110 §13.2.2 precedence:
        // 1. If-Match -> 2. If-Unmodified-Since (only if If-Match absent)
        // 3. If-None-Match -> 4. If-Modified-Since (only if If-None-Match absent)
        boolean hasIfMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_MATCH) != null;
        boolean hasIfNoneMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_NONE_MATCH) != null;

        if (hasIfMatch) {
            String ifMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_MATCH);
            if (!matchesAnyTag(ifMatch, eTag, true)) {
                return Response.status(Response.Status.PRECONDITION_FAILED).tag(eTag);
            }
        }
        else {
            Response.ResponseBuilder unmodified = evaluateIfUnmodifiedSince(lastModified);
            if (unmodified != null) {
                return unmodified.tag(eTag);
            }
        }

        if (hasIfNoneMatch) {
            String ifNoneMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_NONE_MATCH);
            if (matchesAnyTag(ifNoneMatch, eTag, false)) {
                return "GET".equals(method) || "HEAD".equals(method)
                        ? Response.notModified(eTag)
                        : Response.status(Response.Status.PRECONDITION_FAILED).tag(eTag);
            }
            return null;
        }

        Response.ResponseBuilder modified = evaluateIfModifiedSince(lastModified);
        return modified == null ? null : modified.tag(eTag);
    }

    private Response.ResponseBuilder evaluateDatePreconditions(Date lastModified, boolean hasIfMatch, boolean hasIfNoneMatch)
    {
        if (!hasIfMatch) {
            Response.ResponseBuilder unmodified = evaluateIfUnmodifiedSince(lastModified);
            if (unmodified != null) {
                return unmodified;
            }
        }
        if (!hasIfNoneMatch) {
            return evaluateIfModifiedSince(lastModified);
        }
        return null;
    }

    private Response.ResponseBuilder evaluateIfUnmodifiedSince(Date lastModified)
    {
        String ifUnmodifiedSince = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_UNMODIFIED_SINCE);
        if (ifUnmodifiedSince != null) {
            Date unmodified = HeaderUtil.parseDate(ifUnmodifiedSince);
            if ((lastModified.getTime() / 1000L) > (unmodified.getTime() / 1000L)) {
                return Response.status(Response.Status.PRECONDITION_FAILED);
            }
        }
        return null;
    }

    private Response.ResponseBuilder evaluateIfModifiedSince(Date lastModified)
    {
        String ifModifiedSince = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_MODIFIED_SINCE);
        if (ifModifiedSince != null && ("GET".equals(method) || "HEAD".equals(method))) {
            Date since = HeaderUtil.parseDate(ifModifiedSince);
            if ((lastModified.getTime() / 1000L) <= (since.getTime() / 1000L)) {
                return Response.notModified();
            }
        }
        return null;
    }

    private static boolean matchesAnyTag(String headerValue, EntityTag current, boolean strongComparison)
    {
        for (String raw : HeaderUtil.splitOutsideQuotes(headerValue, ',')) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("*".equals(trimmed)) {
                return true;
            }
            EntityTag candidate = HeaderUtil.parseEntityTag(trimmed);
            if (strongComparison) {
                if (!current.isWeak() && !candidate.isWeak() && current.getValue().equals(candidate.getValue())) {
                    return true;
                }
            }
            else if (current.getValue().equals(candidate.getValue())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Response.ResponseBuilder evaluatePreconditions()
    {
        String ifMatch = headers.getHeaderString(jakarta.ws.rs.core.HttpHeaders.IF_MATCH);
        if (ifMatch != null) {
            return Response.status(Response.Status.PRECONDITION_FAILED);
        }
        return null;
    }

    @Override
    public String getMethod()
    {
        return method;
    }

    @Override
    public void setMethod(String method)
    {
        this.method = requireNonNull(method, "method is null");
    }

    @Override
    public MultivaluedMap<String, String> getHeaders()
    {
        return headers.getRequestHeaders();
    }

    @Override
    public String getHeaderString(String name)
    {
        return headers.getHeaderString(name);
    }

    @Override
    public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate)
    {
        return headers.containsHeaderString(name, valueSeparatorRegex, valuePredicate);
    }

    @Override
    public Date getDate()
    {
        return headers.getDate();
    }

    @Override
    public Locale getLanguage()
    {
        return headers.getLanguage();
    }

    @Override
    public int getLength()
    {
        return headers.getLength();
    }

    @Override
    public MediaType getMediaType()
    {
        return headers.getMediaType();
    }

    @Override
    public List<MediaType> getAcceptableMediaTypes()
    {
        return headers.getAcceptableMediaTypes();
    }

    @Override
    public List<Locale> getAcceptableLanguages()
    {
        return headers.getAcceptableLanguages();
    }

    @Override
    public Map<String, Cookie> getCookies()
    {
        return headers.getCookies();
    }

    @Override
    public boolean hasEntity()
    {
        return entityStreamReplaced || body.isReadable();
    }

    @Override
    public InputStream getEntityStream()
    {
        if (entityStream == null) {
            entityStream = new ByteBufInputStream(body, false);
        }
        return entityStream;
    }

    @Override
    public void setEntityStream(InputStream input)
    {
        this.entityStream = requireNonNull(input, "input is null");
        this.entityStreamReplaced = true;
        this.cachedFormParams = null;
    }

    @Override
    public SecurityContext getSecurityContext()
    {
        return securityContext;
    }

    @Override
    public void setSecurityContext(SecurityContext context)
    {
        this.securityContext = requireNonNull(context, "context is null");
    }

    @Override
    public void abortWith(Response response)
    {
        this.abortedResponse = requireNonNull(response, "response is null");
    }

    private static final class LiveUriInfo
            implements UriInfo
    {
        private UriInfo delegate;

        LiveUriInfo(UriInfo delegate)
        {
            this.delegate = delegate;
        }

        void setDelegate(UriInfo delegate)
        {
            this.delegate = delegate;
        }

        @Override
        public String getPath()
        {
            return delegate.getPath();
        }

        @Override
        public String getPath(boolean decode)
        {
            return delegate.getPath(decode);
        }

        @Override
        public List<PathSegment> getPathSegments()
        {
            return delegate.getPathSegments();
        }

        @Override
        public List<PathSegment> getPathSegments(boolean decode)
        {
            return delegate.getPathSegments(decode);
        }

        @Override
        public URI getRequestUri()
        {
            return delegate.getRequestUri();
        }

        @Override
        public UriBuilder getRequestUriBuilder()
        {
            return delegate.getRequestUriBuilder();
        }

        @Override
        public URI getAbsolutePath()
        {
            return delegate.getAbsolutePath();
        }

        @Override
        public UriBuilder getAbsolutePathBuilder()
        {
            return delegate.getAbsolutePathBuilder();
        }

        @Override
        public URI getBaseUri()
        {
            return delegate.getBaseUri();
        }

        @Override
        public UriBuilder getBaseUriBuilder()
        {
            return delegate.getBaseUriBuilder();
        }

        @Override
        public MultivaluedMap<String, String> getPathParameters()
        {
            return delegate.getPathParameters();
        }

        @Override
        public MultivaluedMap<String, String> getPathParameters(boolean decode)
        {
            return delegate.getPathParameters(decode);
        }

        @Override
        public MultivaluedMap<String, String> getQueryParameters()
        {
            return delegate.getQueryParameters();
        }

        @Override
        public MultivaluedMap<String, String> getQueryParameters(boolean decode)
        {
            return delegate.getQueryParameters(decode);
        }

        @Override
        public List<String> getMatchedURIs()
        {
            return delegate.getMatchedURIs();
        }

        @Override
        public List<String> getMatchedURIs(boolean decode)
        {
            return delegate.getMatchedURIs(decode);
        }

        @Override
        public List<Object> getMatchedResources()
        {
            return delegate.getMatchedResources();
        }

        @Override
        public String getMatchedResourceTemplate()
        {
            return delegate.getMatchedResourceTemplate();
        }

        @Override
        public URI resolve(URI uri)
        {
            return delegate.resolve(uri);
        }

        @Override
        public URI relativize(URI uri)
        {
            return delegate.relativize(uri);
        }
    }
}
