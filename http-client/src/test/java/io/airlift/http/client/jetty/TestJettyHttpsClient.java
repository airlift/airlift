package io.airlift.http.client.jetty;

import io.airlift.http.client.AbstractHttpClientTest;
import io.airlift.http.client.EchoServlet;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StreamingResponse;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.DetectorConnectionFactory;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

import static com.google.common.io.Resources.getResource;
import static io.airlift.http.client.HttpUriBuilder.uriBuilderFrom;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestJettyHttpsClient
        extends AbstractHttpClientTest
{
    private static final HeaderName X_TEST_HEADER = HeaderName.of("X-Test");
    private static final HeaderName X_API_KEY = HeaderName.of("X-Api-Key");

    TestJettyHttpsClient()
    {
        super(getResource("localhost.keystore").toString());
    }

    @Override
    protected HttpClientConfig createClientConfig()
    {
        return new HttpClientConfig()
                .setHttp2Enabled(false)
                .setKeyStorePath(getResource("localhost.keystore").getPath())
                .setKeyStorePassword("changeit")
                .setTrustStorePath(getResource("localhost.truststore").getPath())
                .setTrustStorePassword("changeit");
    }

    @Override
    public Optional<StreamingResponse> executeStreamingRequest(CloseableTestHttpServer server, Request request)
    {
        HttpClientConfig config = createClientConfig();
        addKeystore(config);

        JettyHttpClient client = server.createClient(config);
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

        try (JettyHttpClient client = server.createClient(config)) {
            return client.execute(request, responseHandler);
        }
    }

    private static void addKeystore(HttpClientConfig config)
    {
        config.setKeyStorePath(getResource("localhost.keystore").getPath())
                .setKeyStorePassword("changeit")
                .setTrustStorePath(getResource("localhost.truststore").getPath())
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

            try (JettyHttpClient client = new JettyHttpClient("test", createClientConfig())) {
                assertThatThrownBy(() -> client.execute(request, new ExceptionResponseHandler()))
                        .isInstanceOf(IOException.class);
            }
        }
    }

    @Test
    public void testCredentialHeadersAreNotSentToAnotherSchemeOnTheSamePort()
            throws Exception
    {
        EchoServlet servlet = new EchoServlet();
        Server server = startHttpAndHttpsServer(servlet);
        try {
            int port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
            URI httpsTarget = new URI("https", null, "localhost", port, "/https-target", null, null);
            Request request = prepareGet()
                    .setUri(uriBuilderFrom(new URI("http", null, "localhost", port, "/", null, null))
                            .addParameter("redirect", httpsTarget.toString())
                            .build())
                    .setCredentialHeader(X_API_KEY, "secret")
                    .setHeader(X_TEST_HEADER, "visible")
                    .build();

            try (JettyHttpClient client = new JettyHttpClient("test", createClientConfig())) {
                StatusResponse response = client.execute(request, createStatusResponseHandler());
                assertThat(response.getStatusCode()).isEqualTo(200);
            }
            assertThat(servlet.getRequestUri()).isEqualTo(httpsTarget);
            assertThat(servlet.getRequestHeaders(X_API_KEY)).isEmpty();
            assertThat(servlet.getRequestHeaders(X_TEST_HEADER)).containsExactly("visible");
        }
        finally {
            server.stop();
        }
    }

    // a single port serving both HTTP and HTTPS, so a redirect can change only the scheme
    private static Server startHttpAndHttpsServer(EchoServlet servlet)
            throws Exception
    {
        Server server = new Server();

        HttpConfiguration httpConfiguration = new HttpConfiguration();
        httpConfiguration.addCustomizer(new SecureRequestCustomizer(false));
        HttpConnectionFactory http = new HttpConnectionFactory(httpConfiguration);

        SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
        sslContextFactory.setKeyStorePath(getResource("localhost.keystore").toString());
        sslContextFactory.setKeyStorePassword("changeit");
        SslConnectionFactory tls = new SslConnectionFactory(sslContextFactory, http.getProtocol());

        ServerConnector connector = new ServerConnector(server, new DetectorConnectionFactory(tls), http);
        connector.setHost("127.0.0.1");
        server.addConnector(connector);

        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.addServlet(new ServletHolder(servlet), "/*");
        server.setHandler(context);

        server.start();
        return server;
    }
}
