package io.airlift.http.client.netty;

import io.airlift.http.client.HttpClientConfig;

public class TestNettyHttpClientWithVirtualThreads
        extends TestNettyHttpClient
{
    @Override
    protected HttpClientConfig createClientConfig()
    {
        return super.createClientConfig()
                .setUseVirtualThreads(true);
    }
}
