package io.airlift.http.client.netty;

import io.airlift.http.client.HttpClientConfig;

public class TestNettyHttpClientSocksProxyHttp2
        extends TestNettyHttpClientSocksProxy
{
    @Override
    protected HttpClientConfig createClientConfig()
    {
        return super.createClientConfig()
                .setHttp2Enabled(true);
    }
}
