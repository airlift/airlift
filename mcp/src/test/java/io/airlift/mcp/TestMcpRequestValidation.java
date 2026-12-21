package io.airlift.mcp;

import com.google.common.collect.ImmutableMap;
import io.airlift.http.client.BodyGenerator;
import io.airlift.http.client.Request;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.server.HttpServerInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.Optional;

import static com.google.common.net.MediaType.JSON_UTF_8;
import static com.google.inject.Scopes.SINGLETON;
import static io.airlift.http.client.HeaderNames.ACCEPT;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.HeaderNames.ORIGIN;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.http.client.StreamingBodyGenerator.streamingBodyGenerator;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.mcp.TestingIdentityMapper.ERRORED_IDENTITY;
import static io.airlift.mcp.TestingIdentityMapper.EXPECTED_IDENTITY;
import static io.airlift.mcp.TestingIdentityMapper.IDENTITY_HEADER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
public class TestMcpRequestValidation
{
    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";
    private static final int MAX_REQUEST_SIZE = 1000;

    private final TestingServer server = createServer(ImmutableMap.of("mcp.max-request-size", MAX_REQUEST_SIZE + "B", "mcp.allowed-origins", "https://good.example.com"));

    @AfterAll
    public void close()
    {
        server.close();
    }

    @Test
    public void testMaxRequestSize()
    {
        assertThat(post(PING + " ".repeat(MAX_REQUEST_SIZE - PING.length()), EXPECTED_IDENTITY).getStatusCode()).isEqualTo(200);

        StringResponse response = post(PING + " ".repeat(MAX_REQUEST_SIZE - PING.length() + 1), EXPECTED_IDENTITY);
        assertThat(response.getStatusCode()).isEqualTo(400);
        assertThat(response.getBody()).contains("Request body exceeds the maximum size of %s bytes".formatted(MAX_REQUEST_SIZE));

        // the error path also reads the body
        assertThat(post(PING + " ".repeat(MAX_REQUEST_SIZE), ERRORED_IDENTITY).getBody()).contains("This identity cannot catch a break");
    }

    @Test
    public void testMaxRequestSizeWithoutContentLength()
    {
        // the error path must not read the rest of the body and use its id
        String body = " ".repeat(MAX_REQUEST_SIZE + 1) + "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}";
        StringResponse response = post(streamingBodyGenerator(JSON_UTF_8, new ByteArrayInputStream(body.getBytes(UTF_8))), EXPECTED_IDENTITY);
        assertThat(response.getStatusCode()).isEqualTo(400);
        assertThat(response.getBody())
                .contains("Request body exceeds the maximum size of %s bytes".formatted(MAX_REQUEST_SIZE))
                .doesNotContainPattern("\"id\"\\s*:\\s*7");
    }

    @Test
    public void testAllowedOrigins()
    {
        assertThat(postWithOrigin(server, "https://good.example.com").getStatusCode()).isEqualTo(200);
        assertThat(postWithOrigin(server, "https://evil.example.com").getStatusCode()).isEqualTo(403);
        assertThat(postWithOrigin(server, "null").getStatusCode()).isEqualTo(403);
    }

    @Test
    public void testAnyOriginAllowedByDefault()
    {
        try (TestingServer defaultServer = createServer(ImmutableMap.of())) {
            assertThat(postWithOrigin(defaultServer, "https://evil.example.com").getStatusCode()).isEqualTo(200);
        }
    }

    private static TestingServer createServer(Map<String, String> properties)
    {
        return new TestingServer(properties, Optional.empty(), builder -> builder
                .withIdentityMapper(TestingIdentity.class, binding -> binding.to(TestingIdentityMapper.class).in(SINGLETON))
                .build());
    }

    private static StringResponse postWithOrigin(TestingServer server, String origin)
    {
        Request request = preparePost(server, createStaticBodyGenerator(PING, UTF_8), EXPECTED_IDENTITY)
                .addHeader(ORIGIN, origin)
                .build();
        return server.httpClient().execute(request, createStringResponseHandler());
    }

    private StringResponse post(String body, String identity)
    {
        return post(createStaticBodyGenerator(body, UTF_8), identity);
    }

    private StringResponse post(BodyGenerator body, String identity)
    {
        return server.httpClient().execute(preparePost(server, body, identity).build(), createStringResponseHandler());
    }

    private static Request.Builder preparePost(TestingServer server, BodyGenerator body, String identity)
    {
        return Request.Builder.preparePost()
                .setUri(server.injector().getInstance(HttpServerInfo.class).getHttpUri().resolve("/mcp"))
                .addHeader(CONTENT_TYPE, "application/json")
                .addHeader(ACCEPT, "application/json, text/event-stream")
                .addHeader(IDENTITY_HEADER, identity)
                .setBodyGenerator(body);
    }
}
