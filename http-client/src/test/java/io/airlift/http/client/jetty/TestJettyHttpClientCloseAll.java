package io.airlift.http.client.jetty;

import org.eclipse.jetty.client.Connection;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TestJettyHttpClientCloseAll
{
    @Test
    void closeAllContinuesAfterAFailingConnection()
    {
        StubConnection failing = new StubConnection();
        failing.throwOnClose = true;
        StubConnection survivor = new StubConnection();

        JettyHttpClient.closeAll(List.<Connection>of(failing, survivor));

        // every pooled connection must be attempted even when one close() throws
        assertThat(survivor.closed).isTrue();
        assertThat(failing.closeAttempts).isEqualTo(1);
    }

    private static class StubConnection
            implements Connection
    {
        private boolean throwOnClose;
        private boolean closed;
        private int closeAttempts;

        @Override
        public void close()
        {
            closeAttempts++;
            if (throwOnClose) {
                throw new IllegalStateException("connection close failure");
            }
            closed = true;
        }

        @Override
        public boolean isClosed()
        {
            return closed;
        }

        @Override
        public void send(Request request, Response.CompleteListener listener) {}
    }
}
