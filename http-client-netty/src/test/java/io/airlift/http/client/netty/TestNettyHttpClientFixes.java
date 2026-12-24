package io.airlift.http.client.netty;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.encoder.Encoder;
import com.github.luben.zstd.Zstd;
import io.airlift.http.client.BodyGenerator;
import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.Response;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StreamingBodyGenerator;
import io.airlift.http.client.StreamingResponse;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.compression.DecompressionException;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.units.DataSize.Unit.KILOBYTE;
import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class TestNettyHttpClientFixes
{
    private static final byte[] SAMPLE_DATA = "airlift-netty-decompressor-test-payload-".repeat(64).getBytes(StandardCharsets.UTF_8);

    @Test
    public void testTruncatedGzipFails()
            throws Exception
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(SAMPLE_DATA);
        }
        byte[] compressed = out.toByteArray();
        assertTruncatedFails("gzip", Arrays.copyOf(compressed, compressed.length - 4));
    }

    @Test
    public void testTruncatedDeflateFails()
            throws Exception
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflate = new DeflaterOutputStream(out)) {
            deflate.write(SAMPLE_DATA);
        }
        byte[] compressed = out.toByteArray();
        assertTruncatedFails("deflate", Arrays.copyOf(compressed, compressed.length - 4));
    }

    @Test
    public void testTruncatedBrotliFails()
            throws Exception
    {
        assumeTrue(Brotli4jLoader.isAvailable(), "Brotli native library unavailable");
        byte[] compressed = Encoder.compress(SAMPLE_DATA);
        assertTruncatedFails("br", Arrays.copyOf(compressed, compressed.length - 2));
    }

    @Test
    public void testTruncatedZstdFails()
            throws Exception
    {
        byte[] compressed = Zstd.compress(SAMPLE_DATA);
        assertTruncatedFails("zstd", Arrays.copyOf(compressed, compressed.length - 4));
    }

    private static void assertTruncatedFails(String encoding, byte[] truncated)
            throws Exception
    {
        try (NettyResponseDecompressor decompressor = NettyResponseDecompressor.create(encoding, true, true, true)) {
            assertThat(decompressor).isNotNull();
            ByteBuf buf = Unpooled.wrappedBuffer(truncated);
            try {
                assertThatThrownBy(() -> {
                    decompressor.decode(buf, _ -> {});
                    decompressor.finish(_ -> {});
                }).isInstanceOfAny(IOException.class, DecompressionException.class);
            }
            finally {
                buf.release();
            }
        }
    }

    @Test
    @Timeout(15)
    public void testCallbackPoolScalesPastMinThreadsForNestedRequests()
            throws Exception
    {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptThread = Thread.ofVirtual().start(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        Socket socket = serverSocket.accept();
                        Thread.ofVirtual().start(() -> serveSimpleHttp(socket, "ok"));
                    }
                    catch (IOException ignored) {
                        return;
                    }
                }
            });
            URI baseUri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort());
            HttpClientConfig config = new HttpClientConfig()
                    .setHttp2Enabled(false)
                    .setMinThreads(2)
                    .setMaxThreads(8);
            try (NettyHttpClient client = new NettyHttpClient("scale-test", config)) {
                CountDownLatch allOuterInHandler = new CountDownLatch(4);
                ResponseHandler<String, RuntimeException> nestedHandler = new ResponseHandler<>()
                {
                    @Override
                    public String handleException(Request request, Exception exception)
                    {
                        throw new RuntimeException(exception);
                    }

                    @Override
                    public String handle(Request request, Response response)
                    {
                        allOuterInHandler.countDown();
                        try {
                            assertThat(allOuterInHandler.await(10, SECONDS)).isTrue();
                        }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        StatusResponse inner = client.execute(prepareGet().setUri(baseUri.resolve("/inner")).build(), createStatusResponseHandler());
                        assertThat(inner.getStatusCode()).isEqualTo(200);
                        return "nested-ok";
                    }
                };
                List<HttpResponseFuture<String>> futures = List.of(
                        client.executeAsync(prepareGet().setUri(baseUri.resolve("/outer/1")).build(), nestedHandler),
                        client.executeAsync(prepareGet().setUri(baseUri.resolve("/outer/2")).build(), nestedHandler),
                        client.executeAsync(prepareGet().setUri(baseUri.resolve("/outer/3")).build(), nestedHandler),
                        client.executeAsync(prepareGet().setUri(baseUri.resolve("/outer/4")).build(), nestedHandler));
                for (HttpResponseFuture<String> future : futures) {
                    assertThat(future.get(10, SECONDS)).isEqualTo("nested-ok");
                }
            }
            finally {
                serverSocket.close();
                acceptThread.join(1000);
            }
        }
    }

    @Test
    @Timeout(15)
    public void testCloseFailsPendingFuturesPromptly()
            throws Exception
    {
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket socket = serverSocket.accept()) {
                    readHeaders(socket.getInputStream());
                    requestReceived.countDown();
                    releaseServer.await(15, SECONDS);
                }
                catch (Exception ignored) {
                }
            });
            NettyHttpClient client = new NettyHttpClient("close-test", new HttpClientConfig().setHttp2Enabled(false));
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/hang");
            HttpResponseFuture<StatusResponse> future = client.executeAsync(prepareGet().setUri(uri).build(), createStatusResponseHandler());
            assertThat(requestReceived.await(5, SECONDS)).isTrue();

            client.close();
            assertThatThrownBy(() -> future.get(5, SECONDS))
                    .isInstanceOf(ExecutionException.class);
            releaseServer.countDown();
            server.join(1000);
        }
    }

    @Test
    @Timeout(15)
    public void testEarlyFinalResponseClosesHttp1Connection()
            throws Exception
    {
        AtomicInteger acceptedConnections = new AtomicInteger();
        CountDownLatch firstWritten = new CountDownLatch(1);
        CountDownLatch allowMoreBody = new CountDownLatch(1);
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                while (!serverSocket.isClosed()) {
                    try (Socket socket = serverSocket.accept()) {
                        int connectionNumber = acceptedConnections.incrementAndGet();
                        readHeaders(socket.getInputStream());
                        if (connectionNumber == 1) {
                            // Wait until the client is actively mid-upload before sending the early final response
                            firstWritten.await(5, SECONDS);
                        }
                        OutputStream out = socket.getOutputStream();
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        if (connectionNumber == 1) {
                            // Wait briefly for the client to close this mid-upload connection
                            socket.setSoTimeout(3000);
                            try {
                                while (socket.getInputStream().read() != -1) {
                                    // drain
                                }
                            }
                            catch (IOException ignored) {
                            }
                        }
                    }
                    catch (IOException | InterruptedException ignored) {
                        return;
                    }
                }
            });
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/early");
            try (NettyHttpClient client = new NettyHttpClient("early-response", new HttpClientConfig().setHttp2Enabled(false))) {
                byte[] largeChunk = new byte[256 * 1024];
                BodyGenerator slowBody = StreamingBodyGenerator.streamingBodyGenerator(new SlowInputStream(largeChunk, firstWritten, allowMoreBody));
                Request first = preparePost()
                        .setUri(uri)
                        .setBodyGenerator(slowBody)
                        .build();
                StringResponse response1 = client.execute(first, createStringResponseHandler());
                assertThat(firstWritten.getCount()).isZero();
                allowMoreBody.countDown();
                assertThat(response1.getStatusCode()).isEqualTo(200);
                assertThat(response1.getBody()).isEqualTo("ok");

                // Next request must NOT reuse the connection whose upload was aborted early
                StringResponse response2 = client.execute(prepareGet().setUri(uri).build(), createStringResponseHandler());
                assertThat(response2.getStatusCode()).isEqualTo(200);
                assertThat(acceptedConnections.get()).isEqualTo(2);
            }
            finally {
                serverSocket.close();
                server.join(1000);
            }
        }
    }

    @Test
    @Timeout(15)
    public void testEarlyFinalResponseKeepsHttp2ConnectionReusable()
            throws Exception
    {
        AtomicInteger acceptedConnections = new AtomicInteger();
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>()
                    {
                        @Override
                        protected void initChannel(SocketChannel ch)
                        {
                            acceptedConnections.incrementAndGet();
                            ch.pipeline().addLast(Http2FrameCodecBuilder.forServer().build());
                            ch.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<>()
                            {
                                @Override
                                protected void initChannel(Channel stream)
                                {
                                    stream.pipeline().addLast(new ChannelDuplexHandler()
                                    {
                                        @Override
                                        public void channelRead(ChannelHandlerContext ctx, Object msg)
                                        {
                                            if (msg instanceof Http2HeadersFrame) {
                                                // Reply immediately before reading any client DATA frames
                                                Http2Headers headers = new DefaultHttp2Headers()
                                                        .status("200")
                                                        .set("content-length", "2");
                                                ctx.write(new DefaultHttp2HeadersFrame(headers, false));
                                                ctx.writeAndFlush(new DefaultHttp2DataFrame(
                                                        Unpooled.copiedBuffer("ok", StandardCharsets.US_ASCII), true));
                                                return;
                                            }
                                            io.netty.util.ReferenceCountUtil.release(msg);
                                        }
                                    });
                                }
                            }));
                        }
                    });
            Channel serverChannel = bootstrap.bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
            try {
                int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
                URI uri = URI.create("http://127.0.0.1:" + port + "/h2-early");
                try (NettyHttpClient client = new NettyHttpClient("h2-early-response", new HttpClientConfig().setHttp2Enabled(true))) {
                    byte[] chunk = new byte[256 * 1024];
                    CountDownLatch firstWritten = new CountDownLatch(1);
                    CountDownLatch allowMoreBody = new CountDownLatch(1);
                    BodyGenerator slowBody = StreamingBodyGenerator.streamingBodyGenerator(new SlowInputStream(chunk, firstWritten, allowMoreBody));
                    StringResponse response1 = client.execute(
                            preparePost().setUri(uri).setBodyGenerator(slowBody).build(),
                            createStringResponseHandler());
                    allowMoreBody.countDown();
                    assertThat(response1.getStatusCode()).isEqualTo(200);
                    assertThat(response1.getBody()).isEqualTo("ok");

                    StringResponse response2 = client.execute(
                            prepareGet().setUri(uri).build(),
                            createStringResponseHandler());
                    assertThat(response2.getStatusCode()).isEqualTo(200);
                    assertThat(response2.getBody()).isEqualTo("ok");
                    assertThat(acceptedConnections.get()).isEqualTo(1);
                }
            }
            finally {
                serverChannel.close().sync();
            }
        }
        finally {
            group.shutdownGracefully(0, 1, SECONDS).sync();
        }
    }

    @Test
    @Timeout(15)
    public void testMalformedHttp1ChunkedResponseFails()
            throws Exception
    {
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket socket = serverSocket.accept()) {
                    readHeaders(socket.getInputStream());
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nNOTHEX\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                catch (IOException ignored) {
                }
            });
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/bad-chunk");
            try (NettyHttpClient client = new NettyHttpClient("bad-chunk", new HttpClientConfig().setHttp2Enabled(false))) {
                assertThatThrownBy(() -> client.execute(prepareGet().setUri(uri).build(), createStringResponseHandler()))
                        .isInstanceOfAny(UncheckedIOException.class, NumberFormatException.class);
            }
            finally {
                server.join(1000);
            }
        }
    }

    @Test
    @Timeout(15)
    public void testInvalidRedirectLocationFailsPromptly()
            throws Exception
    {
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket socket = serverSocket.accept()) {
                    readHeaders(socket.getInputStream());
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 302 Found\r\nLocation: http://[::invalid\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                catch (IOException ignored) {
                }
            });
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/redirect");
            try (NettyHttpClient client = new NettyHttpClient("bad-redirect", new HttpClientConfig().setHttp2Enabled(false))) {
                HttpResponseFuture<StatusResponse> future = client.executeAsync(
                        prepareGet().setUri(uri).setFollowRedirects(true).build(),
                        createStatusResponseHandler());
                assertThatThrownBy(() -> future.get(5, SECONDS))
                        .isInstanceOf(ExecutionException.class);
            }
            finally {
                server.join(1000);
            }
        }
    }

    @Test
    @Timeout(15)
    public void testRedirect307WithConsumedStreamingBodyFails()
            throws Exception
    {
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket socket = serverSocket.accept()) {
                    readHeaders(socket.getInputStream());
                    // Drain body briefly before responding 307
                    socket.getInputStream().read(new byte[16]);
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 307 Temporary Redirect\r\nLocation: /target\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                catch (IOException ignored) {
                }
            });
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/upload");
            try (NettyHttpClient client = new NettyHttpClient("redirect-307", new HttpClientConfig().setHttp2Enabled(false))) {
                BodyGenerator body = StreamingBodyGenerator.streamingBodyGenerator(
                        new ByteArrayInputStream("streaming-payload".getBytes(StandardCharsets.UTF_8)));
                Request request = preparePost()
                        .setUri(uri)
                        .setBodyGenerator(body)
                        .setFollowRedirects(true)
                        .build();
                assertThatThrownBy(() -> client.execute(request, createStringResponseHandler()))
                        .isInstanceOf(Exception.class);
            }
            finally {
                server.join(1000);
            }
        }
    }

    @Test
    @Timeout(30)
    public void testConsumerQueueBackpressureHandlesSlowLargeResponse()
            throws Exception
    {
        int totalBytes = 3 * 1024 * 1024;
        byte[] chunk = new byte[64 * 1024];
        Arrays.fill(chunk, (byte) 'Z');
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket socket = serverSocket.accept()) {
                    readHeaders(socket.getInputStream());
                    OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + totalBytes + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    int sent = 0;
                    while (sent < totalBytes) {
                        int n = Math.min(chunk.length, totalBytes - sent);
                        out.write(chunk, 0, n);
                        sent += n;
                    }
                    out.flush();
                }
                catch (IOException ignored) {
                }
            });
            URI uri = URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + "/large");
            try (NettyHttpClient client = new NettyHttpClient("backpressure-test", new HttpClientConfig().setHttp2Enabled(false))) {
                StreamingResponse response = client.executeStreaming(prepareGet().setUri(uri).build());
                try (InputStream in = response.getInputStream()) {
                    byte[] buf = new byte[32 * 1024];
                    int readTotal = 0;
                    int reads = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        readTotal += n;
                        if ((++reads % 8) == 0) {
                            Thread.sleep(5);
                        }
                    }
                    assertThat(readTotal).isEqualTo(totalBytes);
                }
                finally {
                    response.close();
                }
            }
            finally {
                server.join(1000);
            }
        }
    }

    @Test
    public void testUnsupportedHttpClientConfigPropertiesRejected()
    {
        List<Consumer<HttpClientConfig>> mutators = List.of(
                config -> config.setDestinationIdleTimeout(new Duration(5, SECONDS)),
                config -> config.setRequestBufferSize(DataSize.of(32, KILOBYTE)),
                config -> config.setMaxRequestHeaderSize(DataSize.of(32, KILOBYTE)),
                config -> config.setMaxHeapMemory(DataSize.of(32, MEGABYTE)),
                config -> config.setMaxDirectMemory(DataSize.of(32, MEGABYTE)),
                config -> config.setHttp2ConnectionStripes(2),
                config -> config.setRecordRequestComplete(false),
                config -> config.setConnectBlocking(true),
                config -> config.setTimeoutThreads(2),
                config -> config.setTimeoutConcurrency(2),
                config -> config.setStrictEventOrdering(true),
                config -> config.setTrackMemoryAllocations(true));

        List<String> expectedNames = List.of(
                "http-client.destination-idle-timeout",
                "http-client.request-buffer-size",
                "http-client.max-request-header-size",
                "http-client.max-heap-memory",
                "http-client.max-direct-memory",
                "http-client.http2.connection-stripes",
                "http-client.record-request-complete",
                "http-client.connect-blocking",
                "http-client.timeout-threads",
                "http-client.timeout-concurrency",
                "http-client.strict-event-ordering",
                "http-client.track-memory-allocations");

        for (int i = 0; i < mutators.size(); i++) {
            HttpClientConfig config = new HttpClientConfig();
            mutators.get(i).accept(config);
            String expected = expectedNames.get(i);
            assertThatThrownBy(() -> NettyHttpClientFactory.validateSupportedConfig(config))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(expected);
        }
    }

    private static void serveSimpleHttp(Socket socket, String body)
    {
        try (Socket s = socket) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] responseBytes = ("HTTP/1.1 200 OK\r\nContent-Length: " + body.length() + "\r\nConnection: keep-alive\r\n\r\n" + body)
                    .getBytes(StandardCharsets.US_ASCII);
            while (readHeaders(in)) {
                out.write(responseBytes);
                out.flush();
            }
        }
        catch (IOException ignored) {
        }
    }

    private static boolean readHeaders(InputStream in)
            throws IOException
    {
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        int b;
        while ((b = in.read()) != -1) {
            if (b == end[matched]) {
                matched++;
                if (matched == end.length) {
                    return true;
                }
            }
            else {
                matched = (b == '\r') ? 1 : 0;
            }
        }
        return false;
    }

    private static final class SlowInputStream
            extends InputStream
    {
        private final byte[] chunk;
        private final CountDownLatch firstWritten;
        private final CountDownLatch allowMoreBody;
        private int stage;
        private int pos;

        SlowInputStream(byte[] chunk, CountDownLatch firstWritten, CountDownLatch allowMoreBody)
        {
            this.chunk = chunk;
            this.firstWritten = firstWritten;
            this.allowMoreBody = allowMoreBody;
        }

        @Override
        public int read()
        {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len)
        {
            if (stage >= 2) {
                return -1;
            }
            if (pos >= chunk.length) {
                if (stage == 0) {
                    firstWritten.countDown();
                    try {
                        allowMoreBody.await(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                stage++;
                pos = 0;
                if (stage >= 2) {
                    return -1;
                }
            }
            int copy = Math.min(len, chunk.length - pos);
            System.arraycopy(chunk, pos, b, off, copy);
            pos += copy;
            return copy;
        }
    }
}
