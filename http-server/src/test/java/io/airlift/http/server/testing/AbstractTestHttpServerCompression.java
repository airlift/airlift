package io.airlift.http.server.testing;

import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.StringResponseHandler;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.ServerFeature;
import io.airlift.node.NodeInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;

import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public abstract class AbstractTestHttpServerCompression
{
    @Parameter
    private String serverImplementation;

    @Test
    void testCompressionRoundTrip()
            throws Exception
    {
        TestingHttpServer server = createTestingHttpServer(DUMMY_TEXT.substring(0, minCompressionSize()));

        try {
            server.start();
            try (HttpClient client = new NettyHttpClient("test-compression", httpClientConfig())) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        .setHeader(HeaderName.of("Accept-Encoding"), acceptEncoding())
                        .build();
                StringResponseHandler.StringResponse execute = client.execute(request, createStringResponseHandler());
                assertThat(execute.getStatusCode()).isEqualTo(200);
                assertThat(execute.getBody()).isEqualTo(DUMMY_TEXT.substring(0, minCompressionSize()));
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testCompressedServerSideButNotSupportedClientSide()
            throws Exception
    {
        TestingHttpServer server = createTestingHttpServer(DUMMY_TEXT.repeat(10));

        try {
            server.start();
            try (HttpClient client = new NettyHttpClient("test-compression", new HttpClientConfig())) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        .setHeader(HeaderName.of("Accept-Encoding"), acceptEncoding())
                        .build();
                StringResponseHandler.StringResponse execute = client.execute(request, createStringResponseHandler());
                assertThat(execute.getStatusCode()).isEqualTo(200);
                assertThat(execute.getHeader(HeaderName.of("Content-Encoding")).orElseThrow()).isEqualTo(acceptEncoding());
                assertThat(execute.getBody()).isNotEqualTo(DUMMY_TEXT.repeat(10));
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testNotCompressedWhenBelowThreshold()
            throws Exception
    {
        TestingHttpServer server = createTestingHttpServer(DUMMY_TEXT.substring(0, minCompressionSize() - 1));

        try {
            server.start();
            // Create client without compression enabled
            try (HttpClient client = new NettyHttpClient("test-compression", new HttpClientConfig())) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        // We still accept compression but server should respond with raw data
                        .setHeader(HeaderName.of("Accept-Encoding"), acceptEncoding())
                        .build();
                StringResponseHandler.StringResponse execute = client.execute(request, createStringResponseHandler());
                assertThat(execute.getStatusCode()).isEqualTo(200);
                assertThat(execute.getBody()).isEqualTo(DUMMY_TEXT.substring(0, minCompressionSize() - 1));
            }
        }
        finally {
            server.stop();
        }
    }

    abstract HttpServerConfig httpServerConfig();

    abstract HttpClientConfig httpClientConfig();

    abstract String acceptEncoding();

    abstract int minCompressionSize();

    private TestingHttpServer createTestingHttpServer(String responseText)
            throws IOException
    {
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerConfig config = httpServerConfig().setImplementation(serverImplementation);
        HttpConfig httpConfig = new HttpConfig().setHttpPort(0);
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.of(httpConfig), Optional.empty(), nodeInfo);
        return new TestingHttpServer(
                "testing",
                httpServerInfo,
                nodeInfo,
                config,
                Optional.of(httpConfig),
                Optional.empty(),
                new ContentEncodingHandler(responseText),
                Set.of(),
                Set.of(),
                ServerFeature.defaults(),
                ClientCertificate.NONE);
    }

    private static class ContentEncodingHandler
            implements HttpHandler
    {
        private final String responseText;

        public ContentEncodingHandler(String responseText)
        {
            this.responseText = requireNonNull(responseText, "responseText is null");
        }

        @Override
        public void handle(HttpRequest req, HttpResponse resp)
                throws IOException
        {
            resp.setStatus(200);
            resp.setContentType("text/plain");
            resp.getWriter().write(responseText);
        }
    }

    private static final String DUMMY_TEXT =
            """
            Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut
            labore et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris
            nisi ut aliquip ex ea commodo consequat. Duis aute irure dolor in reprehenderit in voluptate velit
            esse cillum dolore eu fugiat nulla pariatur. Excepteur sint occaecat cupidatat non proident,
            sunt in culpa qui officia deserunt mollit anim id est laborum.""";
}
