package io.airlift.http.client.netty;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.ResponseMetadata;
import io.netty.handler.codec.http.HttpHeaders;

import java.util.Map;

import static java.util.Objects.requireNonNull;

final class NettyResponseMetadata
        implements ResponseMetadata
{
    private final HttpVersion httpVersion;
    private final int statusCode;
    private final ListMultimap<HeaderName, String> headers;

    NettyResponseMetadata(HttpVersion httpVersion, int statusCode, ListMultimap<HeaderName, String> headers)
    {
        this.httpVersion = requireNonNull(httpVersion, "httpVersion is null");
        this.statusCode = statusCode;
        this.headers = requireNonNull(headers, "headers is null");
    }

    @Override
    public HttpVersion getHttpVersion()
    {
        return httpVersion;
    }

    @Override
    public int getStatusCode()
    {
        return statusCode;
    }

    @Override
    public ListMultimap<HeaderName, String> getHeaders()
    {
        return headers;
    }

    static ListMultimap<HeaderName, String> toHeadersMap(HttpHeaders headers)
    {
        ImmutableListMultimap.Builder<HeaderName, String> builder = ImmutableListMultimap.builder();
        var iterator = headers.iteratorCharSequence();
        while (iterator.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = iterator.next();
            builder.put(HeaderName.of(entry.getKey()), entry.getValue().toString());
        }
        return builder.build();
    }
}
