package io.airlift.http.client.spi;

import com.google.common.collect.ListMultimap;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.Response;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.SegmentedInputStream;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

import static com.google.common.base.MoreObjects.toStringHelper;
import static java.util.Objects.requireNonNull;

public final class BufferedResponse
        implements Response
{
    private static final byte[] EMPTY_BODY = new byte[0];

    private final ResponseMetadata metadata;
    private final Content content;
    private final InputStream inputStream;
    private final int length;

    public BufferedResponse(ResponseMetadata metadata, ResponseBody body)
    {
        this.metadata = requireNonNull(metadata, "metadata is null");
        requireNonNull(body, "body is null");
        this.length = body.length();
        if (length == 0) {
            this.content = new BytesContent(EMPTY_BODY);
            this.inputStream = new ByteArrayInputStream(EMPTY_BODY);
        }
        else if (body.isSingleArray()) {
            byte[] bytes = body.segments().getFirst();
            this.content = new BytesContent(bytes);
            this.inputStream = new ByteArrayInputStream(bytes);
        }
        else {
            SegmentedInputStream segmentedInputStream = new SegmentedInputStream(body.segments(), length);
            this.content = new InputStreamContent(segmentedInputStream);
            this.inputStream = segmentedInputStream;
        }
    }

    @Override
    public int getStatusCode()
    {
        return metadata.getStatusCode();
    }

    @Override
    public HttpVersion getHttpVersion()
    {
        return metadata.getHttpVersion();
    }

    @Override
    public ListMultimap<HeaderName, String> getHeaders()
    {
        return metadata.getHeaders();
    }

    @Override
    public Content getContent()
    {
        return content;
    }

    @Override
    public InputStream getInputStream()
    {
        return inputStream;
    }

    @Override
    public long getBytesRead()
    {
        return length;
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .add("statusCode", getStatusCode())
                .add("headers", getHeaders())
                .toString();
    }
}
