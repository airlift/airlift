package io.airlift.http.client.netty;

import io.airlift.http.client.spi.RollingFileLogSupport;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;

import static io.airlift.http.client.netty.HttpRequestEvent.createHttpRequestEvent;

class DefaultHttpClientLogger
        implements HttpClientLogger
{
    private final RollingFileLogSupport<HttpRequestEvent> logSupport;

    DefaultHttpClientLogger(
            String filename,
            int maxHistory,
            int queueSize,
            DataSize bufferSize,
            Duration flushInterval,
            long maxFileSizeInBytes,
            boolean compressionEnabled)
    {
        this.logSupport = new RollingFileLogSupport<>(
                filename,
                maxHistory,
                queueSize,
                bufferSize,
                flushInterval,
                maxFileSizeInBytes,
                compressionEnabled,
                true,
                new HttpClientLogLayout());
    }

    @Override
    public void log(RequestInfo requestInfo, ResponseInfo responseInfo)
    {
        logSupport.append(createHttpRequestEvent(requestInfo, responseInfo));
    }

    @Override
    public void close()
    {
        logSupport.stop();
    }

    @Override
    public int getQueueSize()
    {
        return logSupport.getQueueSize();
    }
}
