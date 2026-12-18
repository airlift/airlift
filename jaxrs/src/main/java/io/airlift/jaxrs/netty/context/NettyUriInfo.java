package io.airlift.jaxrs.netty.context;

import io.airlift.http.server.netty.PercentDecoder;
import io.netty.handler.codec.http.QueryStringDecoder;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

public final class NettyUriInfo
        implements UriInfo
{
    private final URI baseUri;
    private final String rawPath;
    private final String rawQuery;
    private final Map<String, String> pathParams;
    private final String matchedTemplate;
    private final Object matchedResource;

    private URI cachedRequestUri;
    private URI cachedAbsolutePath;
    private String cachedDecodedPath;
    private MultivaluedMap<String, String> cachedQueryParams;
    private MultivaluedMap<String, String> cachedRawQueryParams;
    private MultivaluedMap<String, String> cachedPathParams;

    public NettyUriInfo(
            URI baseUri,
            String rawPath,
            String rawQuery,
            Map<String, String> pathParams,
            String matchedTemplate,
            Object matchedResource)
    {
        this.baseUri = requireNonNull(baseUri, "baseUri is null");
        this.rawPath = requireNonNull(rawPath, "rawPath is null");
        this.rawQuery = rawQuery;
        this.pathParams = pathParams == null ? Map.of() : pathParams;
        this.matchedTemplate = matchedTemplate;
        this.matchedResource = matchedResource;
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
            segments.add(new SimplePathSegment(decode ? decodePercent(part) : part, new MultivaluedHashMap<>()));
        }
        return segments;
    }

    @Override
    public URI getRequestUri()
    {
        if (cachedRequestUri == null) {
            String base = stripTrailingSlash(baseUri.toString());
            String uri = rawQuery == null ? base + rawPath : base + rawPath + "?" + rawQuery;
            cachedRequestUri = URI.create(uri);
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
            cachedAbsolutePath = URI.create(stripTrailingSlash(baseUri.toString()) + rawPath);
        }
        return cachedAbsolutePath;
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
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        for (Map.Entry<String, String> entry : pathParams.entrySet()) {
            String value = decode ? decodePercent(entry.getValue()) : entry.getValue();
            map.putSingle(entry.getKey(), value);
        }
        if (decode) {
            cachedPathParams = map;
        }
        return map;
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
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return map;
        }
        if (decode) {
            QueryStringDecoder decoder = new QueryStringDecoder("?" + rawQuery, StandardCharsets.UTF_8);
            for (Map.Entry<String, List<String>> entry : decoder.parameters().entrySet()) {
                map.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        else {
            for (String pair : rawQuery.split("&")) {
                if (pair.isEmpty()) {
                    continue;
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
        return map;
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
        return List.of(getPath(decode));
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
        if (!java.util.Objects.equals(request.getScheme(), target.getScheme())
                || !java.util.Objects.equals(request.getRawAuthority(), target.getRawAuthority())) {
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
}
