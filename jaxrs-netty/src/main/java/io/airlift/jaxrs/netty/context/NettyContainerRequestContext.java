package io.airlift.jaxrs.netty.context;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.jaxrs.JaxrsMatchedMethod;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.airlift.jaxrs.spi.JaxrsMatchedMethodProvider;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.handler.codec.http.QueryStringDecoder;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

public final class NettyContainerRequestContext
        implements ContainerRequestContext,
                   HttpHeaders,
                   JaxrsMatchedMethodProvider,
                   Request
{
    private static final int MAX_FORM_PARAMS = 4096;

    private final NettyHttpHeaders headers;
    private final ByteBuf body;
    private final LiveUriInfo liveUriInfo;
    private String method;
    private SecurityContext securityContext;
    private InputStream entityStream;
    private boolean entityStreamReplaced;
    private Map<String, List<String>> cachedDecodedFormParams;
    private Map<String, List<String>> cachedRawFormParams;
    private Map<String, Object> properties;
    private Response abortedResponse;
    private HttpRequest httpRequest;
    private HttpResponse httpResponse;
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

    public void applyRouteMatch(Map<String, String> pathParams, String matchedTemplate, Object matchedResource)
    {
        UriInfo current = this.liveUriInfo.getDelegate();
        if (current instanceof NettyUriInfo nettyUriInfo) {
            this.liveUriInfo.setDelegate(nettyUriInfo.withMatch(matchedTemplate, matchedResource, pathParams));
        }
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

    public Map<String, List<String>> getFormParams(boolean decode)
            throws IOException
    {
        if (decode && cachedDecodedFormParams != null) {
            return cachedDecodedFormParams;
        }
        if (!decode && cachedRawFormParams != null) {
            return cachedRawFormParams;
        }
        String bodyStr;
        if (entityStreamReplaced) {
            bodyStr = new String(entityStream.readAllBytes(), StandardCharsets.UTF_8);
        }
        else {
            bodyStr = body.toString(StandardCharsets.UTF_8);
        }
        if (bodyStr.isEmpty()) {
            cachedDecodedFormParams = Map.of();
            cachedRawFormParams = Map.of();
            return Map.of();
        }
        Map<String, List<String>> rawMap = parseRawFormParams(bodyStr);
        cachedRawFormParams = rawMap;
        if (!decode) {
            return rawMap;
        }
        QueryStringDecoder decoder = new QueryStringDecoder("?" + bodyStr, StandardCharsets.UTF_8, true, MAX_FORM_PARAMS + 1);
        Map<String, List<String>> decoded = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, List<String>> entry : decoder.parameters().entrySet()) {
            List<String> values = entry.getValue();
            count += values.size();
            if (count > MAX_FORM_PARAMS) {
                throw new BadRequestException("Too many form parameters");
            }
            decoded.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(values)));
        }
        cachedDecodedFormParams = Collections.unmodifiableMap(decoded);
        return cachedDecodedFormParams;
    }

    private static Map<String, List<String>> parseRawFormParams(String bodyStr)
    {
        Map<String, List<String>> map = new LinkedHashMap<>();
        int count = 0;
        int start = 0;
        int len = bodyStr.length();
        while (start <= len) {
            int amp = bodyStr.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            if (end > start) {
                count++;
                if (count > MAX_FORM_PARAMS) {
                    throw new BadRequestException("Too many form parameters");
                }
                int eq = bodyStr.indexOf('=', start);
                String key;
                String value;
                if (eq >= 0 && eq < end) {
                    key = bodyStr.substring(start, eq);
                    value = bodyStr.substring(eq + 1, end);
                }
                else {
                    key = bodyStr.substring(start, end);
                    value = "";
                }
                map.computeIfAbsent(key, _ -> new ArrayList<>(1)).add(value);
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        Map<String, List<String>> unmodifiable = new LinkedHashMap<>(map.size());
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            unmodifiable.put(entry.getKey(), Collections.unmodifiableList(entry.getValue()));
        }
        return Collections.unmodifiableMap(unmodifiable);
    }

    public NettyHttpHeaders getNettyHttpHeaders()
    {
        return headers;
    }

    @Override
    public List<String> getRequestHeader(String name)
    {
        return headers.getRequestHeader(name);
    }

    @Override
    public MultivaluedMap<String, String> getRequestHeaders()
    {
        return headers.getRequestHeaders();
    }

    public HttpRequest getHttpRequest()
    {
        return httpRequest;
    }

    public void setHttpRequest(HttpRequest httpRequest)
    {
        this.httpRequest = httpRequest;
        if (httpRequest != null && properties != null && !properties.isEmpty()) {
            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                if (httpRequest.getAttribute(entry.getKey()) == null) {
                    httpRequest.setAttribute(entry.getKey(), entry.getValue());
                }
            }
            properties.clear();
        }
    }

    public HttpResponse getHttpResponse()
    {
        return httpResponse;
    }

    public void setHttpResponse(HttpResponse httpResponse)
    {
        this.httpResponse = httpResponse;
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
    public Optional<JaxrsMatchedMethod> getMatchedMethod()
    {
        ResourceMethodInvoker invoker = this.matchedInvoker;
        if (invoker == null) {
            return Optional.empty();
        }
        return Optional.of(new JaxrsMatchedMethod(invoker.getResourceInstance().getClass(), invoker.getMethod()));
    }

    @Override
    public Object getProperty(String name)
    {
        if (httpRequest != null) {
            return httpRequest.getAttribute(name);
        }
        if (properties == null) {
            return null;
        }
        Object value = properties.get(name);
        if (value == null) {
            return switch (name) {
                case "jakarta.servlet.request.X509Certificate" -> properties.get(HttpRequest.X509_CERTIFICATE_ATTRIBUTE);
                case "jakarta.servlet.request.cipher_suite" -> properties.get(HttpRequest.CIPHER_SUITE_ATTRIBUTE);
                case "jakarta.servlet.request.ssl_session_id" -> properties.get(HttpRequest.SSL_SESSION_ID_ATTRIBUTE);
                default -> null;
            };
        }
        return value;
    }

    @Override
    public Collection<String> getPropertyNames()
    {
        if (httpRequest != null) {
            return Collections.unmodifiableCollection(new ArrayList<>(httpRequest.getAttributes().keySet()));
        }
        return properties == null ? List.of() : Collections.unmodifiableCollection(new ArrayList<>(properties.keySet()));
    }

    public Map<String, Object> getPropertiesMap()
    {
        if (httpRequest != null) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(httpRequest.getAttributes()));
        }
        return properties == null ? Map.of() : Collections.unmodifiableMap(properties);
    }

    @Override
    public void setProperty(String name, Object object)
    {
        if (httpRequest != null) {
            httpRequest.setAttribute(name, object);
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
        if (httpRequest != null) {
            httpRequest.setAttribute(name, null);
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
        if (matchedInvoker != null) {
            throw new IllegalStateException("Cannot modify request URI after resource matching");
        }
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
        URI explicitRequestUri = requestUri.isAbsolute() ? resolved : null;
        this.liveUriInfo.setDelegate(new NettyUriInfo(baseUri, appPath, resolved.getRawQuery(), Map.of(), null, null, explicitRequestUri));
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
            Date unmodified;
            try {
                unmodified = HeaderUtil.parseDate(ifUnmodifiedSince);
            }
            catch (IllegalArgumentException ignored) {
                return null;
            }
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
            Date since;
            try {
                since = HeaderUtil.parseDate(ifModifiedSince);
            }
            catch (IllegalArgumentException ignored) {
                return null;
            }
            if ((lastModified.getTime() / 1000L) <= (since.getTime() / 1000L)) {
                return Response.notModified();
            }
        }
        return null;
    }

    private static boolean matchesAnyTag(String headerValue, EntityTag current, boolean strongComparison)
    {
        for (String raw : splitEntityTags(headerValue)) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("*".equals(trimmed)) {
                return true;
            }
            EntityTag candidate;
            try {
                candidate = HeaderUtil.parseEntityTag(trimmed);
            }
            catch (IllegalArgumentException ignored) {
                continue;
            }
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

    private static List<String> splitEntityTags(String value)
    {
        // RFC 9110: backslash is a literal character inside opaque-tag and does not escape '"'
        List<String> parts = new ArrayList<>();
        boolean inQuotes = false;
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            }
            else if (c == ',' && !inQuotes) {
                parts.add(value.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(value.substring(start));
        return parts;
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
    public boolean containsHeaderString(String name, Predicate<String> valuePredicate)
    {
        return headers.containsHeaderString(name, valuePredicate);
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
        this.cachedDecodedFormParams = null;
        this.cachedRawFormParams = null;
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

        UriInfo getDelegate()
        {
            return delegate;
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
