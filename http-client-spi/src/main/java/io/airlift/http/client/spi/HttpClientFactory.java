package io.airlift.http.client.spi;

import io.airlift.http.client.HttpClient;

public interface HttpClientFactory
{
    String getName();

    HttpClient create(HttpClientContext context);
}
