package io.airlift.api.servertests.multipart;

import com.google.common.io.Resources;
import io.airlift.api.ApiBuilderConfig;
import io.airlift.api.builders.ApiBuilder;
import io.airlift.api.model.ModelService;
import io.airlift.api.model.ModelServices;
import io.airlift.api.openapi.OpenApiMetadata;
import io.airlift.api.openapi.OpenApiProvider;
import io.airlift.api.servertests.ServerTestBase;
import io.airlift.http.client.Request;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.json.JsonMapperProvider;
import jakarta.ws.rs.core.UriBuilder;
import org.apache.http.HttpEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.mime.MultipartEntityBuilder;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.airlift.api.openapi.OpenApiMetadata.OpenApiVersion.OPENAPI_3_2_0;
import static io.airlift.http.client.HeaderNames.CONTENT_ENCODING;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestMultiPartService
        extends ServerTestBase
{
    static final Instant INSTANT = Instant.now();

    private static final File testFile = Path.of(Resources.getResource("test-file.txt").getPath()).toFile();

    public TestMultiPartService()
    {
        super(MultiPartService.class);
    }

    @Test
    public void testMultiPartService()
            throws IOException
    {
        JsonMapper jsonMapper = new JsonMapperProvider().get();

        MultipartEntityBuilder builder = MultipartEntityBuilder.create();
        builder.addTextBody("part", jsonMapper.writeValueAsString(MultiPartService.THE_PART), ContentType.APPLICATION_JSON);
        builder.addBinaryBody("file", testFile);
        HttpEntity entity = builder.build();

        StatusResponse response = doRequest(entity, "public/api/v1/part");
        assertThat(response.getStatusCode()).isEqualTo(204);
    }

    @Test
    public void testMultiPartServiceNoResource()
            throws IOException
    {
        MultipartEntityBuilder builder = MultipartEntityBuilder.create();
        builder.addBinaryBody("file", testFile);
        HttpEntity entity = builder.build();

        StatusResponse response = doRequest(entity, "public/api/v1/part:noresource");
        assertThat(response.getStatusCode()).isEqualTo(204);
    }

    @Test
    public void testBadContent()
            throws IOException
    {
        MultipartEntityBuilder builder = MultipartEntityBuilder.create();
        builder.addTextBody("name", "Ryan Giggs");
        builder.addTextBody("qty", "10", ContentType.APPLICATION_JSON);
        builder.addBinaryBody("file", testFile);
        builder.addTextBody("dateTime", "not a date time");
        HttpEntity entity = builder.build();

        StatusResponse response = doRequest(entity, "public/api/v1/part");
        assertThat(response.getStatusCode()).isEqualTo(400);
    }

    @Test
    public void testMissingBody()
    {
        for (String path : List.of("public/api/v1/part", "public/api/v1/part:noresource")) {
            URI uri = UriBuilder.fromUri(baseUri).path(path).build();
            Request withoutBody = preparePost().setUri(uri).build();
            Request withContentTypeOnly = preparePost()
                    .setUri(uri)
                    .setHeader(CONTENT_TYPE, "multipart/form-data; boundary=x")
                    .build();
            for (Request request : List.of(withoutBody, withContentTypeOnly)) {
                StringResponse response = httpClient.execute(request, createStringResponseHandler());
                assertThat(response.getStatusCode()).isEqualTo(400);
                assertThat(response.getBody()).contains("Missing request body");
            }
        }
    }

    @Test
    public void testMissingContentType()
            throws IOException, InterruptedException
    {
        // Airlift's HTTP client sends a Content-Type with every body
        try (HttpClient client = HttpClient.newHttpClient()) {
            for (String path : List.of("public/api/v1/part", "public/api/v1/part:noresource")) {
                URI uri = UriBuilder.fromUri(baseUri).path(path).build();
                HttpRequest request = HttpRequest.newBuilder(uri).POST(BodyPublishers.ofString("hello")).timeout(Duration.ofSeconds(10)).build();
                HttpResponse<String> response = client.send(request, BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(400);
                assertThat(response.body()).contains("Missing Content-Type header");
            }
        }
    }

    @Test
    public void testInvalidGzipBody()
    {
        URI uri = UriBuilder.fromUri(baseUri).path("public/api/v1/part").build();
        Request request = preparePost()
                .setUri(uri)
                .setHeader(CONTENT_TYPE, "multipart/form-data; boundary=x")
                .setHeader(CONTENT_ENCODING, "gzip")
                .setBodyGenerator(createStaticBodyGenerator("not gzip", UTF_8))
                .build();
        StringResponse response = httpClient.execute(request, createStringResponseHandler());
        assertThat(response.getStatusCode()).isEqualTo(400);
        assertThat(response.getBody()).contains("Could not read multipart form");
    }

    @Test
    public void testMissingResource()
            throws IOException
    {
        List<HttpEntity> entities = new ArrayList<>();
        entities.add(MultipartEntityBuilder.create().build());
        for (String resource : List.of("", "   ", "null")) {
            entities.add(MultipartEntityBuilder.create()
                    .addTextBody("part", resource, ContentType.APPLICATION_JSON)
                    .addBinaryBody("file", testFile)
                    .build());
        }

        for (HttpEntity entity : entities) {
            StringResponse response = httpClient.execute(buildRequest(entity, "public/api/v1/part"), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(400);
            assertThat(response.getBody()).contains("Multipart form must start with a non-null JSON resource part");
        }
    }

    @Test
    public void testResourceRequiredInOpenApi()
    {
        ModelServices modelServices = ApiBuilder.apiBuilder().add(MultiPartService.class).build().modelServices();
        ModelService service = modelServices.services().iterator().next();
        OpenApiProvider provider = OpenApiProvider.create(modelServices, new OpenApiMetadata(Optional.empty(), List.of(), "/", Duration.ofMinutes(5), OPENAPI_3_2_0), ApiBuilderConfig.jackson());
        JsonMapper jsonMapper = new JsonMapperProvider().get();
        JsonNode openApi = jsonMapper.readTree(jsonMapper.writeValueAsString(provider.build(service.service().type(), _ -> true)));
        assertThat(openApi.at("/paths/~1public~1api~1v1~1part/post/requestBody/content/multipart~1form-data/schema/required")).isEqualTo(jsonMapper.readTree("[\"part\"]"));
        assertThat(openApi.at("/paths/~1public~1api~1v1~1part:noresource/post/requestBody/content/multipart~1form-data/schema/required").isMissingNode()).isTrue();
    }

    private StatusResponse doRequest(HttpEntity entity, String path)
            throws IOException
    {
        return httpClient.execute(buildRequest(entity, path), createStatusResponseHandler());
    }

    private Request buildRequest(HttpEntity entity, String path)
            throws IOException
    {
        URI uri = UriBuilder.fromUri(baseUri).path(path).build();
        return preparePost()
                .setUri(uri)
                .setHeader(CONTENT_TYPE, entity.getContentType().getValue())
                .setBodyGenerator(createStaticBodyGenerator(entity.getContent().readAllBytes()))
                .build();
    }
}
