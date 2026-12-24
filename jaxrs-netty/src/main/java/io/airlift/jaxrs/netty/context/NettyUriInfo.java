package io.airlift.jaxrs.netty.context;

import io.airlift.http.server.PercentDecoder;
import io.netty.handler.codec.http.QueryStringDecoder;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public final class NettyUriInfo
        implements UriInfo
{
    private static final int MAX_QUERY_PARAMS = 4096;

    private final URI baseUri;
    private final String rawPath;
    private final String rawQuery;
    private final Map<String, String> pathParams;
    private final String matchedTemplate;
    private final Object matchedResource;
    private final URI explicitRequestUri;

    private URI cachedRequestUri;
    private URI cachedAbsolutePath;
    private String cachedDecodedPath;
    private MultivaluedMap<String, String> cachedQueryParams;
    private MultivaluedMap<String, String> cachedRawQueryParams;
    private MultivaluedMap<String, String> cachedPathParams;
    private MultivaluedMap<String, String> cachedRawPathParams;

    public NettyUriInfo(
            URI baseUri,
            String rawPath,
            String rawQuery,
            Map<String, String> pathParams,
            String matchedTemplate,
            Object matchedResource)
    {
        this(baseUri, rawPath, rawQuery, pathParams, matchedTemplate, matchedResource, null);
    }

    public NettyUriInfo(
            URI baseUri,
            String rawPath,
            String rawQuery,
            Map<String, String> pathParams,
            String matchedTemplate,
            Object matchedResource,
            URI explicitRequestUri)
    {
        this.baseUri = requireNonNull(baseUri, "baseUri is null");
        this.rawPath = requireNonNull(rawPath, "rawPath is null");
        this.rawQuery = rawQuery;
        this.pathParams = pathParams == null ? Map.of() : Map.copyOf(pathParams);
        this.matchedTemplate = matchedTemplate;
        this.matchedResource = matchedResource;
        this.explicitRequestUri = explicitRequestUri;
    }

    public NettyUriInfo withMatch(String matchedTemplate, Object matchedResource, Map<String, String> pathParams)
    {
        return new NettyUriInfo(baseUri, rawPath, rawQuery, pathParams, matchedTemplate, matchedResource, explicitRequestUri);
    }

    @Override
    public String getPath()
    {
        return getPath(true);
    }

    @Override
    public String getPath(boolean decode)
    {
        String path = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        if (!decode) {
            return path;
        }
        if (cachedDecodedPath == null) {
            cachedDecodedPath = decodePercent(path);
        }
        return cachedDecodedPath;
    }

    @Override
    public List<PathSegment> getPathSegments()
    {
        return getPathSegments(true);
    }

    @Override
    public List<PathSegment> getPathSegments(boolean decode)
    {
        String path = getPath(false);
        if (path.isEmpty()) {
            return List.of();
        }
        String[] parts = path.split("/");
        List<PathSegment> segments = new ArrayList<>(parts.length);
        for (String part : parts) {
            int semi = part.indexOf(';');
            String rawSegPath = semi >= 0 ? part.substring(0, semi) : part;
            String segPath = decode ? decodePercent(rawSegPath) : rawSegPath;
            MultivaluedMap<String, String> matrixParams = semi >= 0
                    ? parseMatrixParams(part.substring(semi + 1), decode)
                    : UnmodifiableMultivaluedMap.empty();
            segments.add(new SimplePathSegment(segPath, matrixParams));
        }
        return Collections.unmodifiableList(segments);
    }

    private static MultivaluedMap<String, String> parseMatrixParams(String rawMatrix, boolean decode)
    {
        if (rawMatrix.isEmpty()) {
            return UnmodifiableMultivaluedMap.empty();
        }
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        int start = 0;
        int len = rawMatrix.length();
        while (start <= len) {
            int semi = rawMatrix.indexOf(';', start);
            int end = semi < 0 ? len : semi;
            if (end > start) {
                int eq = rawMatrix.indexOf('=', start);
                String name;
                String value;
                if (eq >= 0 && eq < end) {
                    name = rawMatrix.substring(start, eq);
                    value = rawMatrix.substring(eq + 1, end);
                }
                else {
                    name = rawMatrix.substring(start, end);
                    value = "";
                }
                map.add(decode ? decodePercent(name) : name, decode ? decodePercent(value) : value);
            }
            if (semi < 0) {
                break;
            }
            start = semi + 1;
        }
        return UnmodifiableMultivaluedMap.of(map);
    }

    @Override
    public URI getRequestUri()
    {
        if (cachedRequestUri == null) {
            if (explicitRequestUri != null) {
                cachedRequestUri = explicitRequestUri;
            }
            else {
                String base = stripTrailingSlash(baseUri.toString());
                String uri = rawQuery == null ? base + rawPath : base + rawPath + "?" + rawQuery;
                cachedRequestUri = createCheckedUri(uri);
            }
        }
        return cachedRequestUri;
    }

    @Override
    public UriBuilder getRequestUriBuilder()
    {
        return UriBuilder.fromUri(getRequestUri());
    }

    @Override
    public URI getAbsolutePath()
    {
        if (cachedAbsolutePath == null) {
            if (explicitRequestUri != null) {
                String uriStr = explicitRequestUri.toString();
                int query = uriStr.indexOf('?');
                int frag = uriStr.indexOf('#');
                int cut = uriStr.length();
                if (query >= 0 && query < cut) {
                    cut = query;
                }
                if (frag >= 0 && frag < cut) {
                    cut = frag;
                }
                cachedAbsolutePath = createCheckedUri(uriStr.substring(0, cut));
            }
            else {
                cachedAbsolutePath = createCheckedUri(stripTrailingSlash(baseUri.toString()) + rawPath);
            }
        }
        return cachedAbsolutePath;
    }

    public static boolean hasIllegalUriChars(String uri)
    {
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '{' || c == '}' || c == '|' || c == '^' || c == '`' || c == '\\' || c == '<' || c == '>' || c == '"') {
                return true;
            }
        }
        return false;
    }

    private static URI createCheckedUri(String uri)
    {
        if (hasIllegalUriChars(uri)) {
            throw new BadRequestException("Illegal character in request URI");
        }
        try {
            return URI.create(uri);
        }
        catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid request URI", e);
        }
    }

    @Override
    public UriBuilder getAbsolutePathBuilder()
    {
        return UriBuilder.fromUri(getAbsolutePath());
    }

    @Override
    public URI getBaseUri()
    {
        return baseUri;
    }

    @Override
    public UriBuilder getBaseUriBuilder()
    {
        return UriBuilder.fromUri(baseUri);
    }

    @Override
    public MultivaluedMap<String, String> getPathParameters()
    {
        return getPathParameters(true);
    }

    @Override
    public MultivaluedMap<String, String> getPathParameters(boolean decode)
    {
        if (decode && cachedPathParams != null) {
            return cachedPathParams;
        }
        if (!decode && cachedRawPathParams != null) {
            return cachedRawPathParams;
        }
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        for (Map.Entry<String, String> entry : pathParams.entrySet()) {
            String value = decode ? decodePercent(entry.getValue()) : entry.getValue();
            map.putSingle(entry.getKey(), value);
        }
        MultivaluedMap<String, String> readOnly = UnmodifiableMultivaluedMap.of(map);
        if (decode) {
            cachedPathParams = readOnly;
        }
        else {
            cachedRawPathParams = readOnly;
        }
        return readOnly;
    }

    @Override
    public MultivaluedMap<String, String> getQueryParameters()
    {
        return getQueryParameters(true);
    }

    @Override
    public MultivaluedMap<String, String> getQueryParameters(boolean decode)
    {
        if (decode) {
            if (cachedQueryParams == null) {
                cachedQueryParams = parseQueryParams(true);
            }
            return cachedQueryParams;
        }
        if (cachedRawQueryParams == null) {
            cachedRawQueryParams = parseQueryParams(false);
        }
        return cachedRawQueryParams;
    }

    private MultivaluedMap<String, String> parseQueryParams(boolean decode)
    {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return UnmodifiableMultivaluedMap.empty();
        }
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        if (decode) {
            QueryStringDecoder decoder = new QueryStringDecoder("?" + rawQuery, StandardCharsets.UTF_8, true, MAX_QUERY_PARAMS + 1);
            int count = 0;
            for (Map.Entry<String, List<String>> entry : decoder.parameters().entrySet()) {
                List<String> values = entry.getValue();
                count += values.size();
                if (count > MAX_QUERY_PARAMS) {
                    throw new BadRequestException("Too many query parameters");
                }
                map.put(entry.getKey(), new ArrayList<>(values));
            }
        }
        else {
            int count = 0;
            for (String pair : rawQuery.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                count++;
                if (count > MAX_QUERY_PARAMS) {
                    throw new BadRequestException("Too many query parameters");
                }
                int eq = pair.indexOf('=');
                if (eq >= 0) {
                    map.add(pair.substring(0, eq), pair.substring(eq + 1));
                }
                else {
                    map.add(pair, "");
                }
            }
        }
        return UnmodifiableMultivaluedMap.of(map);
    }

    @Override
    public List<String> getMatchedURIs()
    {
        return getMatchedURIs(true);
    }

    @Override
    public String getMatchedResourceTemplate()
    {
        return matchedTemplate == null ? "" : matchedTemplate;
    }

    @Override
    public List<String> getMatchedURIs(boolean decode)
    {
        return matchedResource == null ? List.of() : List.of(getPath(decode));
    }

    @Override
    public List<Object> getMatchedResources()
    {
        return matchedResource == null ? List.of() : List.of(matchedResource);
    }

    @Override
    public URI resolve(URI uri)
    {
        return baseUri.resolve(uri);
    }

    @Override
    public URI relativize(URI uri)
    {
        requireNonNull(uri, "uri is null");
        URI target = uri.isAbsolute() ? uri : baseUri.resolve(uri);
        URI request = getRequestUri();
        if (!Objects.equals(request.getScheme(), target.getScheme())
                || !Objects.equals(request.getRawAuthority(), target.getRawAuthority())) {
            return target;
        }
        String reqPath = request.getRawPath() == null ? "/" : request.getRawPath();
        int lastSlash = reqPath.lastIndexOf('/');
        String reqDir = lastSlash >= 0 ? reqPath.substring(0, lastSlash + 1) : "/";
        String targetPath = target.getRawPath() == null ? "/" : target.getRawPath();

        String[] reqSegs = splitPathSegments(reqDir);
        String[] tgtSegs = splitPathSegments(targetPath);
        int common = 0;
        while (common < reqSegs.length && common < tgtSegs.length && reqSegs[common].equals(tgtSegs[common])) {
            common++;
        }
        StringBuilder rel = new StringBuilder();
        for (int i = common; i < reqSegs.length; i++) {
            rel.append("../");
        }
        for (int i = common; i < tgtSegs.length; i++) {
            if (i > common) {
                rel.append('/');
            }
            rel.append(tgtSegs[i]);
        }
        if (targetPath.endsWith("/") && rel.length() > 0 && rel.charAt(rel.length() - 1) != '/') {
            rel.append('/');
        }
        if (rel.length() == 0 && targetPath.endsWith("/") && !reqPath.endsWith("/")) {
            rel.append("./");
        }
        else if (rel.length() > 0) {
            int firstSlash = rel.indexOf("/");
            int firstColon = rel.indexOf(":");
            if (firstColon >= 0 && (firstSlash < 0 || firstColon < firstSlash)) {
                rel.insert(0, "./");
            }
        }
        if (target.getRawQuery() != null) {
            rel.append('?').append(target.getRawQuery());
        }
        if (target.getRawFragment() != null) {
            rel.append('#').append(target.getRawFragment());
        }
        return URI.create(rel.toString());
    }

    private static String[] splitPathSegments(String path)
    {
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return new String[0];
        }
        return trimmed.split("/");
    }

    public static String decodePercent(String input)
    {
        return PercentDecoder.decodePercent(input);
    }

    private static String stripTrailingSlash(String s)
    {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private record SimplePathSegment(String path, MultivaluedMap<String, String> matrixParameters)
            implements PathSegment
    {
        @Override
        public String getPath()
        {
            return path;
        }

        @Override
        public MultivaluedMap<String, String> getMatrixParameters()
        {
            return matrixParameters;
        }
    }

    private static final class UnmodifiableMultivaluedMap
            extends AbstractMap<String, List<String>>
            implements MultivaluedMap<String, String>
    {
        private static final UnmodifiableMultivaluedMap EMPTY = new UnmodifiableMultivaluedMap(Map.of());

        private final Map<String, List<String>> delegate;

        private UnmodifiableMultivaluedMap(Map<String, List<String>> delegate)
        {
            this.delegate = delegate;
        }

        static MultivaluedMap<String, String> empty()
        {
            return EMPTY;
        }

        static MultivaluedMap<String, String> of(MultivaluedMap<String, String> source)
        {
            if (source.isEmpty()) {
                return EMPTY;
            }
            Map<String, List<String>> copy = new LinkedHashMap<>(source.size());
            for (Entry<String, List<String>> entry : source.entrySet()) {
                copy.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
            }
            return new UnmodifiableMultivaluedMap(Collections.unmodifiableMap(copy));
        }

        @Override
        public void putSingle(String key, String value)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public void add(String key, String value)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getFirst(String key)
        {
            List<String> values = delegate.get(key);
            return (values == null || values.isEmpty()) ? null : values.getFirst();
        }

        @Override
        public void addAll(String key, String... newValues)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addAll(String key, List<String> valueList)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addFirst(String key, String value)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean equalsIgnoreValueOrder(MultivaluedMap<String, String> otherMap)
        {
            if (this == otherMap) {
                return true;
            }
            if (otherMap == null || size() != otherMap.size()) {
                return false;
            }
            for (Entry<String, List<String>> entry : delegate.entrySet()) {
                List<String> other = otherMap.get(entry.getKey());
                if (other == null || entry.getValue().size() != other.size()) {
                    return false;
                }
                Map<String, Integer> counts = new LinkedHashMap<>(entry.getValue().size());
                for (String v : entry.getValue()) {
                    counts.merge(v, 1, Integer::sum);
                }
                for (String v : other) {
                    Integer rem = counts.get(v);
                    if (rem == null) {
                        return false;
                    }
                    if (rem == 1) {
                        counts.remove(v);
                    }
                    else {
                        counts.put(v, rem - 1);
                    }
                }
                if (!counts.isEmpty()) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public List<String> get(Object key)
        {
            return delegate.get(key);
        }

        @Override
        public boolean containsKey(Object key)
        {
            return delegate.containsKey(key);
        }

        @Override
        public Set<Entry<String, List<String>>> entrySet()
        {
            return delegate.entrySet();
        }
    }
}
