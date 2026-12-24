package io.airlift.http.server.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestNettyStreamAbort
{
    @Test
    public void testHttp1ThrowAfterFlushAbortsAndSettlesOnce(@TempDir Path tempDir)
            throws Exception
    {
        verifyStreamAbort(tempDir, HttpClient.Version.HTTP_1_1);
    }

    @Test
    public void testHttp2ThrowAfterFlushAbortsAndSettlesOnce(@TempDir Path tempDir)
            throws Exception
    {
        verifyStreamAbort(tempDir, HttpClient.Version.HTTP_2);
    }

    private static void verifyStreamAbort(Path tempDir, HttpClient.Version version)
            throws Exception
    {
        Path logFile = tempDir.resolve("access-" + version + ".log");
        HttpRequestLog requestLog = new HttpRequestLog(logFile.toString(), 1, 128, 1024 * 1024, false, true);
        AtomicInteger cancelCallbacks = new AtomicInteger();

        HttpHandler handler = (request, response) -> {
            Object cancelAttr = request.getAttribute(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE);
            if (cancelAttr instanceof CompletableFuture<?> cancelFuture) {
                cancelFuture.whenComplete((_, _) -> cancelCallbacks.incrementAndGet());
            }
            response.setContentType("text/plain");
            OutputStream out = response.getOutputStream();
            out.write("partial".getBytes(StandardCharsets.UTF_8));
            out.flush();
            throw new IOException("boom after flush");
        };

        NettyHttpServer server = new NettyHttpServer(
                "stream-abort",
                new HttpServerConfig().setHttpEnabled(true).setHttpsEnabled(false),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.of(handler),
                false,
                false,
                true,
                null,
                null,
                false,
                false,
                null,
                null,
                requestLog);
        requestLog.start();
        server.start();
        try (HttpClient client = HttpClient.newBuilder().version(version).build()) {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/abort"))
                    .version(version)
                    .method("GET", BodyPublishers.noBody())
                    .build();
            assertThatThrownBy(() -> client.send(req, HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(IOException.class);
        }
        finally {
            server.stop();
            requestLog.stop();
        }

        // Cancellation settles exactly once
        assertThat(cancelCallbacks.get()).isEqualTo(1);
        // Access log records exactly one entry
        List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst()).contains("/abort");
    }
}
