package io.airlift.http.client.netty;

import io.airlift.http.client.AbstractHttpClientTest;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.StreamingResponse;
import io.airlift.http.client.TestingStreamingResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

import static io.airlift.http.client.Request.Builder.prepareGet;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestNettyHttpsClient
        extends AbstractHttpClientTest
{
    TestNettyHttpsClient()
    {
        super(resourcePath("localhost.keystore").toString());
    }

    @Override
    protected HttpClientConfig createClientConfig()
    {
        return new HttpClientConfig()
                .setHttp2Enabled(false)
                .setKeyStorePath(resourcePath("localhost.keystore").toString())
                .setKeyStorePassword("changeit")
                .setTrustStorePath(resourcePath("localhost.truststore").toString())
                .setTrustStorePassword("changeit");
    }

    @Override
    public Optional<StreamingResponse> executeStreamingRequest(CloseableTestHttpServer server, Request request)
    {
        HttpClientConfig config = createClientConfig();
        addKeystore(config);

        HttpClient client = server.createClient(config);
        return Optional.of(new TestingStreamingResponse(() -> client.executeStreaming(request), client));
    }

    @Override
    public <T, E extends Exception> T executeRequest(CloseableTestHttpServer server, Request request, ResponseHandler<T, E> responseHandler)
            throws Exception
    {
        return executeRequest(server, createClientConfig(), request, responseHandler);
    }

    @Override
    public <T, E extends Exception> T executeRequest(CloseableTestHttpServer server, HttpClientConfig config, Request request, ResponseHandler<T, E> responseHandler)
            throws Exception
    {
        addKeystore(config);

        try (HttpClient client = server.createClient(config)) {
            return client.execute(request, responseHandler);
        }
    }

    private static void addKeystore(HttpClientConfig config)
    {
        config.setKeyStorePath(resourcePath("localhost.keystore").toString())
                .setKeyStorePassword("changeit")
                .setTrustStorePath(resourcePath("localhost.truststore").toString())
                .setTrustStorePassword("changeit");
    }

    @Test
    public void testCertHostnameMismatch()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = new URI("https", null, "127.0.0.1", server.baseURI().getPort(), "/", null, null);
            Request request = prepareGet()
                    .setUri(uri)
                    .build();

            try (NettyHttpClient client = new NettyHttpClient("test", createClientConfig())) {
                assertThatThrownBy(() -> client.execute(request, new ExceptionResponseHandler()))
                        .isInstanceOf(IOException.class);
            }
        }
    }
}
