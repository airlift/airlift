package io.airlift.http.client.jetty;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Request;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestConnectionResets
{
    @Test
    public void testRequestSentBeforeAResetDoesNotResetAgain()
    {
        ConnectionResets resets = new ConnectionResets();
        Request failed = request("http://example.com/");
        resets.stamp(failed);

        assertThat(resets.reset(failed, () -> 3)).isEqualTo(3);
        // the request may have failed because of the connections the reset closed
        assertThat(resets.reset(failed, () -> 3)).isEqualTo(-1);
    }

    @Test
    public void testRequestSentAfterAResetResets()
    {
        ConnectionResets resets = new ConnectionResets();
        Request first = request("http://example.com/");
        resets.stamp(first);
        resets.reset(first, () -> 1);

        Request second = request("http://example.com/");
        resets.stamp(second);
        assertThat(resets.reset(second, () -> 1)).isEqualTo(1);
    }

    @Test
    public void testRequestSentDuringAResetDoesNotReset()
    {
        ConnectionResets resets = new ConnectionResets();
        Request failed = request("http://example.com/");
        resets.stamp(failed);
        AtomicReference<Request> concurrent = new AtomicReference<>();
        resets.reset(failed, () -> {
            concurrent.set(request("http://example.com/"));
            resets.stamp(concurrent.get());
            return 1;
        });

        assertThat(resets.reset(concurrent.get(), () -> 1)).isEqualTo(-1);
    }

    @Test
    public void testRequestThatWasNotSentDoesNotReset()
    {
        assertThat(new ConnectionResets().reset(request("http://example.com/"), () -> 1)).isEqualTo(-1);
    }

    @Test
    public void testResetsOfDifferentOriginsAreIndependent()
    {
        ConnectionResets resets = new ConnectionResets();
        Request toA = request("http://example.com/");
        resets.stamp(toA);

        // the origin is the scheme, the host and the port, with the default port made explicit
        Request toAAgain = request("http://EXAMPLE.com:80/");
        resets.stamp(toAAgain);
        Request toB = request("https://example.com/");
        resets.stamp(toB);
        Request toC = request("http://example.com:81/");
        resets.stamp(toC);

        assertThat(resets.reset(toA, () -> 1)).isEqualTo(1);
        assertThat(resets.reset(toAAgain, () -> 1)).isEqualTo(-1);
        assertThat(resets.reset(toB, () -> 1)).isEqualTo(1);
        assertThat(resets.reset(toC, () -> 1)).isEqualTo(1);
    }

    @Test
    public void testConcurrentFailuresResetOnce()
            throws Exception
    {
        ConnectionResets resets = new ConnectionResets();
        int requests = 16;
        List<Request> sent = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            Request request = request("http://example.com/");
            resets.stamp(request);
            sent.add(request);
        }

        AtomicInteger resetsRun = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(requests)) {
            List<Future<?>> futures = new ArrayList<>();
            for (Request request : sent) {
                futures.add(executor.submit(() -> {
                    start.await();
                    resets.reset(request, resetsRun::incrementAndGet);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        assertThat(resetsRun.get()).isEqualTo(1);
    }

    @Test
    public void testResetThatFailedIsNotRepeated()
    {
        ConnectionResets resets = new ConnectionResets();
        Request failed = request("http://example.com/");
        resets.stamp(failed);

        assertThatThrownBy(() -> resets.reset(failed, () -> {
            throw new IllegalStateException("closed");
        }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(resets.reset(failed, () -> 1)).isEqualTo(-1);
    }

    @Test
    public void testLocalInterruptionIsNotATransportFailure()
    {
        Request failed = request("http://example.com/");

        // an interrupted blocking channel read or write is a local failure, not a failure of the server
        assertThat(JettyHttpClient.isTransportFailure(failed, new ClosedByInterruptException())).isFalse();
        // the exact class only: a SocketTimeoutException extends InterruptedIOException, but is a transport failure
        assertThat(JettyHttpClient.isTransportFailure(failed, new InterruptedIOException())).isFalse();
        assertThat(JettyHttpClient.isTransportFailure(failed, new SocketTimeoutException())).isTrue();
        assertThat(JettyHttpClient.isTransportFailure(failed, new IOException())).isTrue();
        assertThat(JettyHttpClient.isTransportFailure(failed, new TimeoutException())).isTrue();
        assertThat(JettyHttpClient.isTransportFailure(failed, new IllegalStateException())).isFalse();
    }

    private static Request request(String uri)
    {
        return new HttpClient().newRequest(uri);
    }
}
