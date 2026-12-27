package io.airlift.http.client.netty;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.ResponseMetadata;
import io.netty.handler.codec.http2.Http2Headers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * {@link ResponseMetadata} backed directly by Netty's {@link Http2Headers}, avoiding
 * per-response {@link ImmutableListMultimap} construction on hot paths that only query
 * individual headers via {@link #getHeader(HeaderName)}.
 */
final class Http2ResponseMetadata
        implements ResponseMetadata
{
    private static final HeaderName CONTENT_ENCODING = HeaderName.of("Content-Encoding");
    private static final HeaderName CONTENT_LENGTH = HeaderName.of("Content-Length");

    private final int statusCode;
    private final Http2Headers h2Headers;
    private final boolean stripEncodingAndLength;
    private volatile ListMultimap<HeaderName, String> cachedHeaders;

    Http2ResponseMetadata(int statusCode, Http2Headers h2Headers, boolean stripEncodingAndLength)
    {
        this.statusCode = statusCode;
        this.h2Headers = requireNonNull(h2Headers, "h2Headers is null");
        this.stripEncodingAndLength = stripEncodingAndLength;
    }

    @Override
    public HttpVersion getHttpVersion()
    {
        return HttpVersion.HTTP_2;
    }

    @Override
    public int getStatusCode()
    {
        return statusCode;
    }

    @Override
    public Optional<String> getHeader(HeaderName name)
    {
        requireNonNull(name, "name is null");
        if (stripEncodingAndLength && (CONTENT_ENCODING.equals(name) || CONTENT_LENGTH.equals(name))) {
            return Optional.empty();
        }
        CharSequence value = h2Headers.get(name.toString());
        return value == null ? Optional.empty() : Optional.of(value.toString());
    }

    @Override
    public List<String> getHeaders(HeaderName name)
    {
        requireNonNull(name, "name is null");
        if (stripEncodingAndLength && (CONTENT_ENCODING.equals(name) || CONTENT_LENGTH.equals(name))) {
            return List.of();
        }
        List<CharSequence> raw = h2Headers.getAll(name.toString());
        if (raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() == 1) {
            return List.of(raw.getFirst().toString());
        }
        List<String> copy = new ArrayList<>(raw.size());
        for (CharSequence value : raw) {
            copy.add(value.toString());
        }
        return List.copyOf(copy);
    }

    @Override
    public ListMultimap<HeaderName, String> getHeaders()
    {
        ListMultimap<HeaderName, String> existing = cachedHeaders;
        if (existing != null) {
            return existing;
        }
        ImmutableListMultimap.Builder<HeaderName, String> builder = ImmutableListMultimap.builder();
        for (Map.Entry<CharSequence, CharSequence> entry : h2Headers) {
            CharSequence key = entry.getKey();
            if (key.length() > 0 && key.charAt(0) == ':') {
                continue;
            }
            HeaderName headerName = HeaderName.of(key);
            if (stripEncodingAndLength && (CONTENT_ENCODING.equals(headerName) || CONTENT_LENGTH.equals(headerName))) {
                continue;
            }
            builder.put(headerName, entry.getValue().toString());
        }
        ListMultimap<HeaderName, String> built = builder.build();
        cachedHeaders = built;
        return built;
    }
}
