package io.airlift.http.client.testing;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.util.concurrent.ListenableFuture;
import io.airlift.http.client.AbstractHttpClientTest.CaptureExceptionResponseHandler;
import io.airlift.http.client.AbstractHttpClientTest.CapturedException;
import io.airlift.http.client.AsyncBodyGenerator;
import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.Request;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.StreamingResponseHandler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.airlift.http.client.AsyncBodyGenerator.asyncBodyGenerator;
import static io.airlift.http.client.HttpStatus.OK;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.ResponseHandlerUtils.propagate;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

public class TestTestingHttpClient
{
    @Test
    public void testExceptionFromProcessor()
            throws Exception
    {
        Request request = prepareGet()
                .setUri(URI.create("http://example.org"))
                .build();

        RuntimeException expectedException = new RuntimeException("test exception");

        HttpResponseFuture<String> future = new TestingHttpClient(_ -> {
            throw expectedException;
        }).executeAsync(request, new CaptureExceptionResponseHandler());

        try {
            future.get();
            fail("expected exception");
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause();
            assertThat(cause).isInstanceOf(CapturedException.class);
            assertThat(cause.getCause()).isEqualTo(expectedException);
        }
    }

    @Test
    public void testAsyncBodyIsRejected()
    {
        // the processor cannot send an asynchronous body, so the client fails the body rather than leave its writes pending
        TestingHttpClient client = new TestingHttpClient(_ -> {
            throw new AssertionError("request was processed");
        });
        List<Consumer<Request>> executions = List.of(
                request -> client.execute(request, createStatusResponseHandler()),
                request -> {
                    var _ = client.executeAsync(request, createStatusResponseHandler());
                },
                client::executeStreaming);
        for (Consumer<Request> execution : executions) {
            AsyncBodyGenerator body = asyncBodyGenerator(directExecutor());
            ListenableFuture<Void> write = body.write(ByteBuffer.allocate(1));
            Request request = preparePost()
                    .setUri(URI.create("http://example.org"))
                    .setBodyGenerator(body)
                    .build();
            assertThatThrownBy(() -> execution.accept(request))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("AsyncBodyGenerator is not supported");
            assertThatThrownBy(write::get).hasCauseInstanceOf(IllegalArgumentException.class);
        }

        // a body another request owns is left to that request
        AsyncBodyGenerator owned = asyncBodyGenerator(directExecutor());
        assertThat(owned.claim()).isTrue();
        ListenableFuture<Void> ownedWrite = owned.write(ByteBuffer.allocate(1));
        Request request = preparePost()
                .setUri(URI.create("http://example.org"))
                .setBodyGenerator(owned)
                .build();
        assertThatThrownBy(() -> client.execute(request, createStatusResponseHandler()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("AsyncBodyGenerator is not supported");
        assertThat(ownedWrite).isNotDone();
    }

    @Test
    public void testStreamingResponseHandler()
            throws Exception
    {
        Request request = prepareGet()
                .setUri(URI.create("http://example.org"))
                .build();

        byte[] body = "0123456789abcdef".repeat(2048).getBytes(US_ASCII);
        AtomicInteger statusCode = new AtomicInteger();
        AtomicInteger chunks = new AtomicInteger();

        HttpResponseFuture<byte[]> future = new TestingHttpClient(_ -> new TestingResponse(OK, ImmutableListMultimap.of(), body))
                .executeAsync(request, new StreamingResponseHandler<byte[], RuntimeException>()
                {
                    @Override
                    public byte[] handleException(Request request, Exception exception)
                    {
                        throw propagate(request, exception);
                    }

                    @Override
                    public BodyConsumer<byte[], RuntimeException> handleHeaders(Request request, ResponseMetadata response)
                    {
                        statusCode.set(response.getStatusCode());
                        ByteArrayOutputStream output = new ByteArrayOutputStream();
                        return new BodyConsumer<>()
                        {
                            @Override
                            public void accept(ByteBuffer content)
                            {
                                chunks.incrementAndGet();
                                byte[] bytes = new byte[content.remaining()];
                                content.get(bytes);
                                output.writeBytes(bytes);
                            }

                            @Override
                            public byte[] complete()
                            {
                                return output.toByteArray();
                            }
                        };
                    }
                });

        assertThat(future.get()).isEqualTo(body);
        assertThat(statusCode.get()).isEqualTo(200);
        assertThat(chunks.get()).isGreaterThan(1);
    }

    @Test
    public void testStreamingBodyConsumerFailureSkipsHandleException()
    {
        Request request = prepareGet()
                .setUri(URI.create("http://example.org"))
                .build();

        IOException consumerFailure = new IOException("consumer failure");

        HttpResponseFuture<String> future = new TestingHttpClient(_ -> new TestingResponse(OK, ImmutableListMultimap.of(), new byte[] {1}))
                .executeAsync(request, new StreamingResponseHandler<String, IOException>()
                {
                    @Override
                    public String handleException(Request request, Exception exception)
                    {
                        return "fallback";
                    }

                    @Override
                    public BodyConsumer<String, IOException> handleHeaders(Request request, ResponseMetadata response)
                    {
                        return new BodyConsumer<>()
                        {
                            @Override
                            public void accept(ByteBuffer content)
                                    throws IOException
                            {
                                throw consumerFailure;
                            }

                            @Override
                            public String complete()
                            {
                                return "complete";
                            }
                        };
                    }
                });

        assertThatThrownBy(future::get)
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isSameAs(consumerFailure);
    }
}
