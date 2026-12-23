package io.airlift.http.client;

import com.google.common.util.concurrent.ListenableFuture;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.airlift.http.client.AsyncBodyGenerator.asyncBodyGenerator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestAsyncBodyGenerator
{
    @Test
    public void testBind()
    {
        // a body is bound once, to the request that claimed it
        AsyncBodyGenerator body = asyncBodyGenerator(directExecutor());
        AsyncBodyGenerator.Sink sink = new AsyncBodyGenerator.Sink()
        {
            @Override
            public ListenableFuture<Void> write(ByteBuffer buffer)
            {
                return immediateVoidFuture();
            }

            @Override
            public void close() {}

            @Override
            public void fail(Throwable cause) {}
        };
        assertThatThrownBy(() -> body.bind(sink))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("body is not claimed by a request");
        assertThat(body.claim()).isTrue();
        assertThat(body.claim()).isFalse();
        body.bind(sink);
        assertThatThrownBy(() -> body.bind(sink))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("body is already bound to a request");
    }
}
