package io.airlift.http.client.netty;

class NoopLogger
        implements HttpClientLogger
{
    @Override
    public void log(RequestInfo requestInfo, ResponseInfo responseInfo) {}

    @Override
    public void close() {}

    @Override
    public int getQueueSize()
    {
        return 0;
    }
}
