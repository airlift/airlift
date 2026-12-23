package io.airlift.http.client.jetty;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.airlift.http.client.AsyncBodyGenerator;
import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpRequestFilter;
import io.airlift.http.client.Request;
import io.airlift.http.client.Response;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.client.RetryableRequestException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static com.google.common.util.concurrent.Uninterruptibles.sleepUninterruptibly;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.airlift.http.client.AsyncBodyGenerator.asyncBodyGenerator;
import static io.airlift.http.client.HttpVersion.HTTP_1;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.ResponseHandlerUtils.propagate;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static io.airlift.units.DataSize.Unit.TERABYTE;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.Executors.newCachedThreadPool;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestAsyncJettyHttpClientHttp2
        extends TestAsyncJettyHttpClient
{
    // a single idle stream already stalled the connection with the blocking streaming body
    private static final int IDLE_STREAMS = 100;
    private static final int ROUNDS = 100;
    private static final int FRAME_SIZE = 64 * 1024;
    private static final ExecutorService EXECUTOR = newCachedThreadPool(daemonThreadsNamed("async-body-%s"));

    @AfterAll
    public static void tearDown()
    {
        EXECUTOR.shutdownNow();
    }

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

    @Test
    @Timeout(60)
    public void testIdleAsyncBodiesDoNotStallHttp2Connection()
            throws Exception
    {
        // Idle full-duplex streams hold no client thread, so with fewer client threads than streams, an active stream on
        // the same HTTP/2 connection keeps making round trips. The streams outlive the client's request timeout, and the
        // active stream's response outgrows the client's size limit, which a streaming handler may raise.
        HttpClientConfig config = createClientConfig()
                .setMaxConnectionsPerServer(1)
                .setMaxThreads(IDLE_STREAMS / 4)
                .setMaxResponseContentLength(DataSize.of(1, MEGABYTE))
                .setRequestTimeout(new Duration(1, SECONDS));
        EchoStreamServlet servlet = new EchoStreamServlet(IDLE_STREAMS);
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(config)) {
            List<AsyncBodyGenerator> idleBodies = new ArrayList<>();
            List<HttpResponseFuture<StatusResponse>> idleResponses = new ArrayList<>();
            for (int i = 0; i < IDLE_STREAMS; i++) {
                AsyncBodyGenerator body = asyncBodyGenerator(EXECUTOR);
                idleBodies.add(body);
                Request request = preparePost()
                        .setUri(server.baseURI())
                        .setBodyGenerator(body)
                        .setRequestTimeout(new Duration(7, DAYS))
                        .build();
                idleResponses.add(client.executeAsync(request, createStatusResponseHandler()));
            }
            servlet.awaitStreamsOpened();

            AsyncBodyGenerator activeBody = asyncBodyGenerator(EXECUTOR);
            // the frame is reused, so each write must leave its position unchanged
            ByteBuffer frame = ByteBuffer.allocate(FRAME_SIZE);
            // a write queued before the request starts completes on the executor, not on the client thread that sends it
            ListenableFuture<String> firstWriteThread = completionThread(activeBody.write(frame));
            EchoByteCounter echo = new EchoByteCounter();
            Request activeRequest = preparePost()
                    .setUri(server.baseURI())
                    .setBodyGenerator(activeBody)
                    .setRequestTimeout(new Duration(7, DAYS))
                    .setMaxResponseContentLength(DataSize.ofBytes(Long.MAX_VALUE))
                    .build();
            // the synchronous client rejects an asynchronous body, leaving it unclaimed and open
            assertThatThrownBy(() -> client.execute(activeRequest, createStatusResponseHandler()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("AsyncBodyGenerator requires executeAsync");
            assertThatThrownBy(() -> client.executeStreaming(activeRequest))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("AsyncBodyGenerator requires executeAsync");
            HttpResponseFuture<Long> activeResponse = client.executeAsync(activeRequest, echo);
            // a second request cannot take the body, and leaves it to the first
            assertThatThrownBy(() -> client.executeAsync(activeRequest, echo)).isInstanceOf(IllegalStateException.class);
            assertThat(firstWriteThread.get(10, SECONDS)).startsWith("async-body-");
            echo.awaitReceived(FRAME_SIZE);
            for (int round = 2; round <= ROUNDS; round++) {
                activeBody.write(frame).get(10, SECONDS);
                echo.awaitReceived((long) round * FRAME_SIZE);
            }

            sleepUninterruptibly(1500, MILLISECONDS);
            activeBody.write(frame).get(10, SECONDS);
            echo.awaitReceived((long) (ROUNDS + 1) * FRAME_SIZE);

            idleBodies.forEach(AsyncBodyGenerator::close);
            activeBody.close();
            for (HttpResponseFuture<StatusResponse> idleResponse : idleResponses) {
                assertThat(idleResponse.get(10, SECONDS).getStatusCode()).isEqualTo(200);
            }
            assertThat(activeResponse.get(10, SECONDS)).isEqualTo((long) (ROUNDS + 1) * FRAME_SIZE);
        }
    }

    @Test
    @Timeout(30)
    public void testAbortedAsyncBody()
            throws Exception
    {
        // Failing the body or cancelling the response fails the request, even one not yet sent or stalled on flow
        // control, and fails the write in flight, the queued write, and later writes. The reset streams return their
        // flow control window to the connection. Closing the client fails the request and its pending writes too.
        UploadServlet servlet = new UploadServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                AutoCloseable _ = servlet.released::countDown;
                JettyHttpClient client = server.createClient(createClientConfig().setMaxConnectionsPerServer(1))) {
            IOException failure = new IOException("body failed");
            AsyncBodyGenerator unsentBody = asyncBodyGenerator(EXECUTOR);
            unsentBody.fail(failure);
            // the request fails with the body's failure rather than try to connect where nothing listens
            Request unsent = preparePost()
                    .setUri(URI.create("http://127.0.0.1:" + findUnusedPort()))
                    .setBodyGenerator(unsentBody)
                    .build();
            assertThatThrownBy(() -> client.executeAsync(unsent, createStatusResponseHandler()).get(10, SECONDS)).hasRootCause(failure);

            HttpResponseFuture<StatusResponse> failed = abortAsyncBody(server, client, servlet, (body, _) -> body.fail(failure), failure);
            assertThatThrownBy(() -> failed.get(10, SECONDS)).hasRootCause(failure);
            assertThat(abortAsyncBody(server, client, servlet, (_, response) -> response.cancel(true), RequestCancelledException.INSTANCE)).isCancelled();

            try (JettyHttpClient closingClient = server.createClient(createClientConfig())) {
                AsyncBodyGenerator body = asyncBodyGenerator(EXECUTOR);
                Request request = preparePost()
                        .setUri(server.baseURI().resolve("/hold"))
                        .setBodyGenerator(body)
                        .build();
                HttpResponseFuture<StatusResponse> response = closingClient.executeAsync(request, createStatusResponseHandler());
                assertThat(servlet.heldRequests.tryAcquire(10, SECONDS)).isTrue();
                List<ListenableFuture<Void>> writes = writePastFlowControlWindow(body);
                closingClient.close();
                assertThat(writes).allSatisfy(write -> assertThatThrownBy(() -> write.get(10, SECONDS)).isInstanceOf(ExecutionException.class));
                assertThatThrownBy(() -> response.get(10, SECONDS)).isInstanceOf(ExecutionException.class);
            }

            // larger than the connection's flow control window
            Request upload = preparePost()
                    .setUri(server.baseURI().resolve("/read"))
                    .setBodyGenerator(createStaticBodyGenerator(new byte[2 * 1024 * 1024]))
                    .build();
            assertThat(client.executeAsync(upload, createStatusResponseHandler()).get(10, SECONDS).getStatusCode()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(30)
    public void testAsyncBodyWritesCompleteInOrder()
            throws Exception
    {
        // Successful writes complete in write order, even on an executor that runs the newest task first
        Deque<Runnable> completions = new ConcurrentLinkedDeque<>();
        AsyncBodyGenerator body = asyncBodyGenerator(completions::push);
        List<ListenableFuture<Void>> writes = new ArrayList<>();
        List<Integer> completionOrder = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ListenableFuture<Void> write = body.write(ByteBuffer.allocate(1024));
            int index = i;
            write.addListener(() -> completionOrder.add(index), directExecutor());
            writes.add(write);
        }
        body.close();
        try (CloseableTestHttpServer server = newServerWithServlet(new UploadServlet());
                JettyHttpClient client = server.createClient(createClientConfig())) {
            Request request = preparePost()
                    .setUri(server.baseURI().resolve("/read"))
                    .setBodyGenerator(body)
                    .build();
            // the request ends only after Jetty has completed every write
            assertThat(client.executeAsync(request, createStatusResponseHandler()).get(10, SECONDS).getStatusCode()).isEqualTo(200);
        }
        for (Runnable completion = completions.poll(); completion != null; completion = completions.poll()) {
            completion.run();
        }
        assertThat(completionOrder).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
        for (ListenableFuture<Void> write : writes) {
            write.get();
        }
    }

    @Test
    @Timeout(30)
    public void testAsyncBodyAfterEarlyResponse()
            throws Exception
    {
        // When the server completes the response without reading the open body, the response is delivered
        // and pending and later writes fail, whether or not the server resets the stream. A closed body is
        // still sent in full.
        try (CloseableTestHttpServer server = newServerWithServlet(new UploadServlet());
                JettyHttpClient client = server.createClient(createClientConfig().setMaxConnectionsPerServer(1))) {
            AsyncBodyGenerator body = asyncBodyGenerator(EXECUTOR);
            List<ListenableFuture<Void>> writes = writePastFlowControlWindow(body);
            List<ListenableFuture<String>> threads = writes.stream().map(TestAsyncJettyHttpClientHttp2::completionThread).toList();
            Request request = preparePost()
                    .setUri(server.baseURI().resolve("/done"))
                    .setBodyGenerator(body)
                    .build();
            assertThat(client.executeAsync(request, createStatusResponseHandler()).get(10, SECONDS).getStatusCode()).isEqualTo(200);
            assertThat(threads).allSatisfy(thread -> assertThat(thread.get(10, SECONDS)).startsWith("async-body-"));
            assertThat(writes).allSatisfy(write -> assertThatThrownBy(write::get).isInstanceOf(ExecutionException.class));
            assertThatThrownBy(() -> body.write(ByteBuffer.allocate(1)).get(10, SECONDS)).isInstanceOf(ExecutionException.class);

            // HTTP/1.1 has no stream reset
            AsyncBodyGenerator http1Body = asyncBodyGenerator(EXECUTOR);
            Request http1Request = preparePost()
                    .setUri(server.baseURI().resolve("/done"))
                    .setBodyGenerator(http1Body)
                    .setVersion(HTTP_1)
                    .build();
            assertThat(client.executeAsync(http1Request, createStatusResponseHandler()).get(10, SECONDS).getStatusCode()).isEqualTo(200);
            assertThatThrownBy(() -> http1Body.write(ByteBuffer.allocate(1)).get(10, SECONDS)).isInstanceOf(ExecutionException.class);

            // the server completes the HTTP/1.1 response before it reads the closed body
            AsyncBodyGenerator closedBody = asyncBodyGenerator(EXECUTOR);
            ListenableFuture<Void> closedWrite = closedBody.write(ByteBuffer.allocate(16 * 1024 * 1024));
            closedBody.close();
            Request closedRequest = preparePost()
                    .setUri(server.baseURI().resolve("/read"))
                    .setBodyGenerator(closedBody)
                    .setVersion(HTTP_1)
                    .build();
            assertThat(client.executeAsync(closedRequest, createStatusResponseHandler()).get(10, SECONDS).getStatusCode()).isEqualTo(200);
            closedWrite.get(10, SECONDS);
        }
    }

    @Test
    @Timeout(30)
    public void testAsyncBodyOfUnsentRequest()
            throws Exception
    {
        // A pending write fails when the body fails before any request takes it
        IOException bodyFailure = new IOException("body failed");
        AsyncBodyGenerator failedBody = asyncBodyGenerator(EXECUTOR);
        ListenableFuture<Void> failedWrite = failedBody.write(ByteBuffer.allocate(1));
        failedBody.fail(bodyFailure);
        assertThatThrownBy(() -> failedWrite.get(10, SECONDS)).hasCause(bodyFailure);
        // and a later write fails with that failure, even after the body is closed
        failedBody.close();
        assertThatThrownBy(() -> failedBody.write(ByteBuffer.allocate(1)).get(10, SECONDS)).hasCause(bodyFailure);

        // or when executeAsync throws
        AsyncBodyGenerator rejectedBody = asyncBodyGenerator(EXECUTOR);
        ListenableFuture<Void> rejectedWrite = rejectedBody.write(ByteBuffer.allocate(1));
        Request rejected = preparePost()
                .setUri(URI.create("http://127.0.0.1:" + findUnusedPort()))
                .setBodyGenerator(rejectedBody)
                .setMaxResponseContentLength(DataSize.of(1, TERABYTE))
                .build();
        try (JettyHttpClient client = new JettyHttpClient("test", createClientConfig())) {
            assertThatThrownBy(() -> client.executeAsync(rejected, createStatusResponseHandler())).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> rejectedWrite.get(10, SECONDS)).hasCauseInstanceOf(IllegalArgumentException.class);

        // or when a request filter throws
        IllegalStateException filterFailure = new IllegalStateException("filter failed");
        HttpRequestFilter filter = _ -> {
            throw filterFailure;
        };
        AsyncBodyGenerator filteredBody = asyncBodyGenerator(EXECUTOR);
        ListenableFuture<Void> filteredWrite = filteredBody.write(ByteBuffer.allocate(1));
        Request filtered = preparePost()
                .setUri(URI.create("http://127.0.0.1:" + findUnusedPort()))
                .setBodyGenerator(filteredBody)
                .build();
        try (JettyHttpClient client = new JettyHttpClient("test", createClientConfig(), List.of(filter))) {
            assertThatThrownBy(() -> client.executeAsync(filtered, createStatusResponseHandler()).get(10, SECONDS)).hasCause(filterFailure);
        }
        assertThatThrownBy(() -> filteredWrite.get(10, SECONDS)).hasCause(filterFailure);

        // or when the request fails, even if its handler recovers from the failure
        AsyncBodyGenerator refusedBody = asyncBodyGenerator(EXECUTOR);
        ListenableFuture<Void> refusedWrite = refusedBody.write(ByteBuffer.allocate(1));
        Request refused = preparePost()
                .setUri(URI.create("http://127.0.0.1:" + findUnusedPort()))
                .setBodyGenerator(refusedBody)
                .build();
        try (JettyHttpClient client = new JettyHttpClient("test", createClientConfig())) {
            assertThat(client.executeAsync(refused, new DefaultOnExceptionResponseHandler("recovered")).get(10, SECONDS)).isEqualTo("recovered");
        }
        assertThatThrownBy(() -> refusedWrite.get(10, SECONDS)).isInstanceOf(ExecutionException.class);

        // a write after the body is closed fails
        AsyncBodyGenerator closedBody = asyncBodyGenerator(EXECUTOR);
        closedBody.close();
        assertThatThrownBy(() -> closedBody.write(ByteBuffer.allocate(1)).get(10, SECONDS)).isInstanceOf(ExecutionException.class);

        // and a write fails when the body's executor rejects its completion
        RejectedExecutionException rejection = new RejectedExecutionException("executor is shut down");
        AsyncBodyGenerator rejectingBody = asyncBodyGenerator(_ -> {
            throw rejection;
        });
        rejectingBody.close();
        assertThatThrownBy(() -> rejectingBody.write(ByteBuffer.allocate(1)).get(10, SECONDS)).hasCause(rejection);
    }

    private static HttpResponseFuture<StatusResponse> abortAsyncBody(
            CloseableTestHttpServer server,
            JettyHttpClient client,
            UploadServlet servlet,
            BiConsumer<AsyncBodyGenerator, HttpResponseFuture<?>> abort,
            Throwable cause)
            throws Exception
    {
        AsyncBodyGenerator body = asyncBodyGenerator(EXECUTOR);
        Request request = preparePost()
                .setUri(server.baseURI().resolve("/hold"))
                .setBodyGenerator(body)
                .build();
        HttpResponseFuture<StatusResponse> response = client.executeAsync(request, createStatusResponseHandler());
        assertThat(servlet.heldRequests.tryAcquire(10, SECONDS)).isTrue();
        List<ListenableFuture<Void>> writes = writePastFlowControlWindow(body);
        List<ListenableFuture<String>> threads = writes.stream().map(TestAsyncJettyHttpClientHttp2::completionThread).toList();
        abort.accept(body, response);
        assertThat(threads).allSatisfy(thread -> assertThat(thread.get(10, SECONDS)).startsWith("async-body-"));
        assertThat(writes).allSatisfy(write -> assertThatThrownBy(write::get).hasCause(cause));
        assertThatThrownBy(() -> body.write(ByteBuffer.allocate(1)).get(10, SECONDS)).hasCause(cause);
        return response;
    }

    private static List<ListenableFuture<Void>> writePastFlowControlWindow(AsyncBodyGenerator body)
    {
        // the server does not read, so the first write stays in flight and the second stays queued
        return List.of(body.write(ByteBuffer.allocate(16 * 1024 * 1024)), body.write(ByteBuffer.allocate(1)));
    }

    private static ListenableFuture<String> completionThread(ListenableFuture<?> future)
    {
        SettableFuture<String> thread = SettableFuture.create();
        future.addListener(() -> thread.set(Thread.currentThread().getName()), directExecutor());
        return thread;
    }

    private static final class EchoStreamServlet
            extends HttpServlet
    {
        private final CountDownLatch streamsOpened;

        EchoStreamServlet(int streams)
        {
            streamsOpened = new CountDownLatch(streams);
        }

        void awaitStreamsOpened()
        {
            assertThat(awaitUninterruptibly(streamsOpened, 10, SECONDS)).isTrue();
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            response.setStatus(200);
            response.flushBuffer();
            streamsOpened.countDown();
            InputStream input = request.getInputStream();
            OutputStream output = response.getOutputStream();
            byte[] buffer = new byte[8192];
            for (int length = input.read(buffer); length >= 0; length = input.read(buffer)) {
                output.write(buffer, 0, length);
                output.flush();
            }
        }
    }

    private static final class EchoByteCounter
            implements StreamingResponseHandler<Long, RuntimeException>
    {
        private final AtomicLong received = new AtomicLong();
        // each arrival of content, or the failure
        private final BlockingQueue<Optional<Exception>> events = new LinkedBlockingQueue<>();

        void awaitReceived(long bytes)
                throws InterruptedException
        {
            while (received.get() < bytes) {
                assertThat(events.poll(10, SECONDS)).isEmpty();
            }
        }

        @Override
        public Long handleException(Request request, Exception exception)
        {
            events.add(Optional.of(exception));
            throw propagate(request, exception);
        }

        @Override
        public BodyConsumer<Long, RuntimeException> handleHeaders(Request request, ResponseMetadata response)
        {
            return new BodyConsumer<>()
            {
                @Override
                public void accept(ByteBuffer content)
                {
                    received.addAndGet(content.remaining());
                    events.add(Optional.empty());
                }

                @Override
                public Long complete()
                {
                    return received.get();
                }
            };
        }
    }

    private static final class UploadServlet
            extends HttpServlet
    {
        private final Semaphore heldRequests = new Semaphore(0);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            switch (request.getRequestURI()) {
                case "/hold" -> {
                    // commit the response, then hold the request without reading its body
                    response.flushBuffer();
                    heldRequests.release();
                    assertThat(awaitUninterruptibly(released, 30, SECONDS)).isTrue();
                }
                case "/read" -> {
                    // complete the response, then read the body
                    response.setContentLength(0);
                    response.flushBuffer();
                    request.getInputStream().transferTo(OutputStream.nullOutputStream());
                }
                default -> {
                    // complete the response without reading the body
                }
            }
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
