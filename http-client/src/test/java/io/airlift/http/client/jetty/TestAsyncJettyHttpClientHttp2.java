package io.airlift.http.client.jetty;

import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.Response;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StreamingResponseHandler;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.client.RetryableRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static com.google.common.util.concurrent.Uninterruptibles.sleepUninterruptibly;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.ResponseHandlerUtils.propagate;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestAsyncJettyHttpClientHttp2
        extends TestAsyncJettyHttpClient
{
    @Override
    protected HttpClientConfig createClientConfig()
    {
        return super.createClientConfig()
                .setHttp2Enabled(true);
    }

    @Test
    @Timeout(30)
    public void testConcurrentHttp2StreamsUnaffectedByEarlyResponse()
            throws Exception
    {
        // Pin the destination to a single shared HTTP/2 connection, then issue a
        // regular request concurrently with one that the server rejects after an
        // early response. The streams must complete independently: rejection
        // delivers 503 while the regular request still gets 200.
        HttpClientConfig config = createClientConfig().setMaxConnectionsPerServer(1);
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet());
                JettyHttpClient client = server.createClient(config)) {
            Request rejected = rejectingUploadRequest(server);
            Request regular = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            HttpResponseFuture<StatusResponse> rejectedFuture = client.executeAsync(rejected, createStatusResponseHandler());
            HttpResponseFuture<StatusResponse> regularFuture = client.executeAsync(regular, createStatusResponseHandler());

            assertThat(rejectedFuture.get().getStatusCode()).isEqualTo(503);
            assertThat(regularFuture.get().getStatusCode()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(30)
    public void testBlockedResponseHandlerDoesNotStallHttp2Connection()
            throws Exception
    {
        // A blocked response handler does not stop other responses on the shared HTTP/2 connection from arriving
        assertBlockedResponseHandlerDoesNotStallConnection(baseUri -> prepareGet()
                .setUri(baseUri)
                .build(), 200);
        // even when the server answers an upload before reading it, so the request ends after the response
        assertBlockedResponseHandlerDoesNotStallConnection(baseUri -> uploadRequest(baseUri.resolve("/upload")), 503);
        // or answers it with a challenge the client has no credentials for, which Jetty replays to the handler
        assertBlockedResponseHandlerDoesNotStallConnection(baseUri -> uploadRequest(baseUri.resolve("/unauthorized")), 401);
        // or redirects it, so the upload is sent again
        assertBlockedResponseHandlerDoesNotStallConnection(baseUri -> uploadRequest(baseUri.resolve("/redirect")), 503);
    }

    private static Request uploadRequest(URI uri)
    {
        return preparePost()
                .setUri(uri)
                // larger than the connection's flow control window
                .setBodyGenerator(createStaticBodyGenerator(new byte[2 * 1024 * 1024]))
                .build();
    }

    private void assertBlockedResponseHandlerDoesNotStallConnection(Function<URI, Request> blockingRequest, int expectedStatus)
            throws Exception
    {
        HttpClientConfig config = createClientConfig().setMaxConnectionsPerServer(1);
        HeldResponseServlet servlet = new HeldResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(config)) {
            Request heldRequest = prepareGet()
                    .setUri(server.baseURI().resolve("/held"))
                    .build();
            HttpResponseFuture<StatusResponse> heldFuture = client.executeAsync(heldRequest, createStatusResponseHandler());
            CountDownLatch heldResponseReceived = new CountDownLatch(1);
            heldFuture.addListener(heldResponseReceived::countDown, directExecutor());
            servlet.awaitHeldRequest();

            Request request = blockingRequest.apply(server.baseURI());
            AtomicReference<Thread> handlerThread = new AtomicReference<>();
            AtomicBoolean unblocked = new AtomicBoolean();
            HttpResponseFuture<Integer> blockingFuture = client.executeAsync(request, new ResponseHandler<Integer, RuntimeException>()
            {
                @Override
                public Integer handleException(Request request, Exception exception)
                {
                    throw propagate(request, exception);
                }

                @Override
                public Integer handle(Request request, Response response)
                {
                    handlerThread.set(Thread.currentThread());
                    servlet.releaseHeldResponse();
                    unblocked.set(awaitUninterruptibly(heldResponseReceived, 10, SECONDS));
                    return response.getStatusCode();
                }
            });

            assertThat(blockingFuture.get()).isEqualTo(expectedStatus);
            assertThat(unblocked.get()).isTrue();
            // nor does it block the thread that sent the request
            assertThat(handlerThread.get()).isNotSameAs(Thread.currentThread());
            assertThat(heldFuture.get().getStatusCode()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(30)
    public void testCloseCompletesPendingResponses()
            throws Exception
    {
        // An early response completes on the client's executor. When slow response handlers fill the executor as
        // the client closes, the executor drops the completions still queued, and every response future must still
        // complete. A round loses some completions only some of the time, so it runs repeatedly.
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet())) {
            Request upload = preparePost()
                    .setUri(server.baseURI())
                    .setBodyGenerator(createStaticBodyGenerator(new byte[1024 * 1024]))
                    .build();
            boolean closedByClient = false;
            for (int round = 0; round < 20; round++) {
                CountDownLatch handling = new CountDownLatch(1);
                ResponseHandler<Integer, RuntimeException> slowHandler = new ResponseHandler<>()
                {
                    @Override
                    public Integer handleException(Request request, Exception exception)
                    {
                        throw propagate(request, exception);
                    }

                    @Override
                    public Integer handle(Request request, Response response)
                    {
                        handling.countDown();
                        sleepUninterruptibly(50, MILLISECONDS);
                        return response.getStatusCode();
                    }
                };
                List<HttpResponseFuture<Integer>> futures = new ArrayList<>();
                try (JettyHttpClient client = server.createClient(createClientConfig().setMaxThreads(16))) {
                    for (int i = 0; i < 64; i++) {
                        futures.add(client.executeAsync(upload, slowHandler));
                    }
                    assertThat(handling.await(10, SECONDS)).isTrue();
                    awaitQueuedWork(client, futures);
                    client.close();
                    for (HttpResponseFuture<Integer> future : futures) {
                        closedByClient |= assertEarlyResponseOrClosed(future);
                    }
                    assertNoPendingResponses(client);
                }
            }
            // some round closed the client while a response was still pending
            assertThat(closedByClient).isTrue();
        }
    }

    // close once the client's executor has queued work, unless every request has already finished
    private static void awaitQueuedWork(JettyHttpClient client, List<HttpResponseFuture<Integer>> futures)
    {
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (client.getThreadPool().getQueueSize() == 0 && !futures.stream().allMatch(Future::isDone)) {
            if (System.nanoTime() > deadline) {
                return;
            }
            sleepUninterruptibly(1, MILLISECONDS);
        }
    }

    // a request either received the early response or failed because the client closed; returns whether it failed with
    // the AsynchronousCloseException that close fails a pending response with
    private static boolean assertEarlyResponseOrClosed(HttpResponseFuture<Integer> future)
            throws InterruptedException, TimeoutException
    {
        // a response handler still running when close stops waiting for the client's threads completes when it returns
        try {
            assertThat(future.get(10, SECONDS)).isEqualTo(503);
            return false;
        }
        catch (ExecutionException e) {
            List<Throwable> causes = getCausalChain(e.getCause());
            assertThat(causes).anySatisfy(cause -> assertThat(cause).satisfiesAnyOf(
                    closed -> assertThat(closed).isInstanceOfAny(IOException.class, RetryableRequestException.class, RejectedExecutionException.class),
                    // Jetty rejects a stream opened on a session the client has closed
                    closed -> assertThat(closed).isInstanceOf(IllegalStateException.class).hasMessage("session closed")));
            return causes.stream().anyMatch(AsynchronousCloseException.class::isInstance);
        }
    }

    @Test
    @Timeout(30)
    public void testFinishedResponsesAreReleased()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet());
                JettyHttpClient client = server.createClient(createClientConfig())) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();
            Request refused = prepareGet()
                    .setUri(URI.create("http://127.0.0.1:" + findUnusedPort()))
                    .build();
            client.executeAsync(request, createStatusResponseHandler()).get();
            client.executeAsync(request, createStatusResponseHandler()).cancel(true);
            assertThatThrownBy(() -> client.executeAsync(refused, createStatusResponseHandler()).get()).isInstanceOf(ExecutionException.class);
            assertNoPendingResponses(client);
        }
    }

    private static void assertNoPendingResponses(JettyHttpClient client)
    {
        // a future leaves the pending set just after it completes
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (client.getPendingResponseCount() > 0 && System.nanoTime() < deadline) {
            sleepUninterruptibly(1, MILLISECONDS);
        }
        assertThat(client.getPendingResponseCount()).isZero();
    }

    @Test
    @Timeout(30)
    public void testBlockedBodyConsumerDoesNotStallHttp2Connection()
            throws Exception
    {
        // A body consumer blocked mid-body does not stop other responses on the shared HTTP/2 connection from arriving
        HttpClientConfig config = createClientConfig().setMaxConnectionsPerServer(1);
        HeldResponseServlet servlet = new HeldResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(config)) {
            Request heldRequest = prepareGet()
                    .setUri(server.baseURI().resolve("/held"))
                    .build();
            HttpResponseFuture<StatusResponse> heldFuture = client.executeAsync(heldRequest, createStatusResponseHandler());
            CountDownLatch heldResponseReceived = new CountDownLatch(1);
            heldFuture.addListener(heldResponseReceived::countDown, directExecutor());
            servlet.awaitHeldRequest();

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();
            AtomicBoolean unblocked = new AtomicBoolean();
            HttpResponseFuture<String> blockingFuture = client.executeAsync(request, new StreamingResponseHandler<String, RuntimeException>()
            {
                @Override
                public String handleException(Request request, Exception exception)
                {
                    throw propagate(request, exception);
                }

                @Override
                public BodyConsumer<String, RuntimeException> handleHeaders(Request request, ResponseMetadata response)
                {
                    StringBuilder body = new StringBuilder();
                    return new BodyConsumer<>()
                    {
                        @Override
                        public void accept(ByteBuffer content)
                        {
                            body.append(US_ASCII.decode(content));
                            if (body.toString().equals("first")) {
                                servlet.releaseHeldResponse();
                                unblocked.set(awaitUninterruptibly(heldResponseReceived, 10, SECONDS));
                            }
                        }

                        @Override
                        public String complete()
                        {
                            return body.toString();
                        }
                    };
                }
            });

            assertThat(blockingFuture.get()).isEqualTo("firstlast");
            assertThat(unblocked.get()).isTrue();
            assertThat(heldFuture.get().getStatusCode()).isEqualTo(200);
        }
    }

    private static final class HeldResponseServlet
            extends HttpServlet
    {
        private final CountDownLatch heldRequestReceived = new CountDownLatch(1);
        private final CountDownLatch heldResponseReleased = new CountDownLatch(1);

        public void awaitHeldRequest()
        {
            assertThat(awaitUninterruptibly(heldRequestReceived, 10, SECONDS)).isTrue();
        }

        public void releaseHeldResponse()
        {
            heldResponseReleased.countDown();
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            if (request.getRequestURI().equals("/held")) {
                heldRequestReceived.countDown();
                awaitUninterruptibly(heldResponseReleased, 10, SECONDS);
                response.setStatus(200);
                return;
            }
            if (request.getRequestURI().equals("/upload")) {
                completeBeforeReadingBody(request, response, 503);
                return;
            }
            if (request.getRequestURI().equals("/unauthorized")) {
                response.setHeader("WWW-Authenticate", "Basic realm=\"test\"");
                completeBeforeReadingBody(request, response, 401);
                return;
            }
            if (request.getRequestURI().equals("/redirect")) {
                response.setHeader("Location", "/upload");
                completeBeforeReadingBody(request, response, 307);
                return;
            }
            // The last chunk arrives after the client has demanded more content
            response.setStatus(200);
            response.getOutputStream().print("first");
            response.flushBuffer();
            sleepUninterruptibly(200, MILLISECONDS);
            response.getOutputStream().print("last");
        }

        // complete the response, then read the body
        private static void completeBeforeReadingBody(HttpServletRequest request, HttpServletResponse response, int status)
                throws IOException
        {
            response.setStatus(status);
            response.getOutputStream().close();
            request.getInputStream().transferTo(OutputStream.nullOutputStream());
        }
    }
}
