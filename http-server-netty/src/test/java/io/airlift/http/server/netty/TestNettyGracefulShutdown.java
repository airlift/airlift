package io.airlift.http.server.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.units.Duration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class TestNettyGracefulShutdown
{
    @Test
    public void testInFlightFinishesAndLateRequestGets503()
            throws Exception
    {
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);

        HttpHandler handler = (request, response) -> {
            if ("/slow".equals(request.getPath())) {
                slowStarted.countDown();
                try {
                    releaseSlow.await(10, TimeUnit.SECONDS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                response.setContentType("text/plain");
                response.getWriter().write("slow-ok");
                return;
            }
            response.setContentType("text/plain");
            response.getWriter().write("fast-ok");
        };

        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setHttpsEnabled(false)
                        .setStopTimeout(new Duration(5, TimeUnit.SECONDS)),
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

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Socket slowSocket = new Socket(InetAddress.getLoopbackAddress(), server.getPort());
                Socket keepAliveSocket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            slowSocket.setSoTimeout(5000);
            keepAliveSocket.setSoTimeout(5000);

            // Warm up keep-alive socket before listener closes on stop()
            OutputStream kaOut = keepAliveSocket.getOutputStream();
            kaOut.write("GET /warmup HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            kaOut.flush();
            String warmup = readHttpResponse(keepAliveSocket.getInputStream());
            assertThat(warmup).contains("200 OK").contains("fast-ok");

            // Start slow in-flight request
            OutputStream slowOut = slowSocket.getOutputStream();
            slowOut.write("GET /slow HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            slowOut.flush();
            assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Begin graceful shutdown on background thread
            Future<?> stopFuture = executor.submit(server::stop);

            // Wait briefly for beginShutdown() to flip shutdown state, then send late request on already-open keep-alive socket
            String lateResponse = "";
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline) {
                kaOut.write("GET /late HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                kaOut.flush();
                lateResponse = readHttpResponse(keepAliveSocket.getInputStream());
                if (lateResponse.contains("503")) {
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(lateResponse).contains("503");

            // Release in-flight request and verify it completes with 200 OK
            releaseSlow.countDown();
            String slowResponse = new String(slowSocket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(slowResponse).contains("200 OK").contains("slow-ok");

            stopFuture.get(5, TimeUnit.SECONDS);
        }
        finally {
            releaseSlow.countDown();
            executor.shutdownNow();
            server.stop();
        }
    }

    private static String readHttpResponse(InputStream in)
            throws Exception
    {
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[1024];
        int contentLength = -1;
        int headerEnd = -1;
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                break;
            }
            sb.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
            if (headerEnd < 0) {
                headerEnd = sb.indexOf("\r\n\r\n");
                if (headerEnd >= 0) {
                    String headers = sb.substring(0, headerEnd);
                    for (String line : headers.split("\r\n")) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                            contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
                        }
                    }
                }
            }
            if (headerEnd >= 0 && contentLength >= 0 && sb.length() >= headerEnd + 4 + contentLength) {
                break;
            }
        }
        return sb.toString();
    }
}
