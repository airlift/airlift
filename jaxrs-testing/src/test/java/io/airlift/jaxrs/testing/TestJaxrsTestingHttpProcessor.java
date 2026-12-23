package io.airlift.jaxrs.testing;

import com.google.common.util.concurrent.ListenableFuture;
import io.airlift.http.client.AsyncBodyGenerator;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.Request;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.testing.TestingHttpClient;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.ByteBuffer;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.airlift.http.client.AsyncBodyGenerator.asyncBodyGenerator;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static java.net.HttpURLConnection.HTTP_OK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

public class TestJaxrsTestingHttpProcessor
{
    private static final JaxrsTestingHttpProcessor PROCESSOR = new JaxrsTestingHttpProcessor(URI.create("http://fake.invalid/"), new GetItResource());
    private static final TestingHttpClient HTTP_CLIENT = new TestingHttpClient(PROCESSOR);

    @Test
    public void test()
    {
        Request request = prepareGet()
                .setUri(URI.create("http://fake.invalid/get-it/get/xyz"))
                .setHeader(HeaderName.of("X-Test"), "abc")
                .build();

        StringResponse response = HTTP_CLIENT.execute(request, createStringResponseHandler());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK.code());
        assertThat(response.getBody()).isEqualTo("Got xyz");
        assertThat(response.getHeader(HeaderName.of("X-Test-Out"))).hasValue("Got abc");
    }

    @Test
    public void testException()
    {
        Request request = prepareGet()
                .setUri(URI.create("http://fake.invalid/get-it/fail/testException"))
                .build();

        try {
            HTTP_CLIENT.execute(request, createStringResponseHandler());
            fail("expected exception");
        }
        catch (TestingException e) {
            assertThat(e.getMessage()).isEqualTo("testException");
        }
    }

    @Test
    public void testAsyncBody()
    {
        // the processor cannot read an asynchronous body, so it fails the body rather than leave its writes pending
        AsyncBodyGenerator body = asyncBodyGenerator(directExecutor());
        ListenableFuture<Void> write = body.write(ByteBuffer.allocate(1));
        Request request = preparePost()
                .setUri(URI.create("http://fake.invalid/get-it/get/xyz"))
                .setBodyGenerator(body)
                .build();

        assertThatThrownBy(() -> PROCESSOR.handle(request)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(write::get).hasCauseInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void testUndefinedResource()
    {
        Request request = prepareGet()
                .setUri(URI.create("http://fake.invalid/unknown"))
                .build();

        StringResponse response = HTTP_CLIENT.execute(request, createStringResponseHandler());
        assertThat(response.getStatusCode()).isEqualTo(404);
    }

    @Test
    public void testOptions()
    {
        Request request = new Request.Builder()
                .setMethod("OPTIONS")
                .setUri(URI.create("http://fake.invalid/get-it/get/xyz"))
                .build();

        StringResponse response = HTTP_CLIENT.execute(request, createStringResponseHandler());

        assertThat(response.getStatusCode()).isEqualTo(HTTP_OK);
        assertThat(response.getHeader(CONTENT_TYPE)).hasValue("application/vnd.sun.wadl+xml");
        assertThat(response.getBody()).startsWith("<?xml ").contains("<application ");
    }

    @Path("get-it")
    public static class GetItResource
    {
        @Path("get/{id}")
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public Response getId(
                @HeaderParam("X-Test") String test,
                @PathParam("id") String id)
        {
            return Response.ok("Got " + id)
                    .header("X-Test-Out", "Got " + test)
                    .build();
        }

        @Path("fail/{message}")
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String fail(@PathParam("message") String errorMessage)
        {
            throw new TestingException(errorMessage);
        }
    }

    private static class TestingException
            extends RuntimeException
    {
        public TestingException(String message)
        {
            super(message);
        }
    }
}
