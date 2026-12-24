package io.airlift.http.server.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class TestNettyHttp1Pipelining
{
    @Test
    public void testPipelinedResponsesPreserveOrderWithSlowFirstRequest()
            throws Exception
    {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        HttpHandler handler = (request, response) -> {
            String path = request.getPath();
            if ("/1".equals(path)) {
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
            }
            response.setContentType("text/plain");
            response.getWriter().write("resp:" + path);
        };

        NettyHttpServer server = startServer(handler);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /1 HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    + "GET /2 HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    + "GET /3 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
            releaseFirst.countDown();

            String responses = readAll(socket.getInputStream());
            int idx1 = responses.indexOf("resp:/1");
            int idx2 = responses.indexOf("resp:/2");
            int idx3 = responses.indexOf("resp:/3");
            assertThat(idx1).isGreaterThanOrEqualTo(0);
            assertThat(idx2).isGreaterThan(idx1);
            assertThat(idx3).isGreaterThan(idx2);
        }
        finally {
            releaseFirst.countDown();
            server.stop();
        }
    }

    @Test
    public void testConnectionCloseStopsQueuedPipelinedRequests()
            throws Exception
    {
        AtomicInteger secondExecuted = new AtomicInteger();
        HttpHandler handler = (request, response) -> {
            if ("/2".equals(request.getPath())) {
                secondExecuted.incrementAndGet();
            }
            response.setContentType("text/plain");
            response.getWriter().write("resp:" + request.getPath());
        };

        NettyHttpServer server = startServer(handler);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /1 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    + "GET /2 HTTP/1.1\r\nHost: localhost\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String responses = readAll(socket.getInputStream());
            assertThat(responses).contains("resp:/1");
            assertThat(responses).doesNotContain("resp:/2");
        }
        finally {
            server.stop();
        }
        assertThat(secondExecuted.get()).isZero();
    }

    @Test
    public void testClientDisconnectWhileRequestsQueued()
            throws Exception
    {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        HttpHandler handler = (request, response) -> {
            if ("/1".equals(request.getPath())) {
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
            }
            response.setContentType("text/plain");
            response.getWriter().write("resp:" + request.getPath());
        };

        NettyHttpServer server = startServer(handler);
        try {
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
                OutputStream out = socket.getOutputStream();
                out.write(("GET /1 HTTP/1.1\r\nHost: localhost\r\n\r\n"
                        + "GET /2 HTTP/1.1\r\nHost: localhost\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            }
            releaseFirst.countDown();

            // Server stays healthy for subsequent requests
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
                socket.setSoTimeout(5000);
                OutputStream out = socket.getOutputStream();
                out.write("GET /ok HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                assertThat(readAll(socket.getInputStream())).contains("resp:/ok");
            }
        }
        finally {
            releaseFirst.countDown();
            server.stop();
        }
    }

    private static NettyHttpServer startServer(HttpHandler handler)
            throws InterruptedException
    {
        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig().setHttpEnabled(true).setHttpsEnabled(false),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.of(handler));
        server.start();
        return server;
    }

    private static void awaitQuietly(CountDownLatch latch)
    {
        try {
            latch.await(10, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String readAll(InputStream in)
            throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
