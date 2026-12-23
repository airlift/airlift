package io.airlift.http.client.jetty;

import org.junit.jupiter.api.Test;

import static io.airlift.http.client.jetty.JettyResponseListener.exceedsLimit;
import static org.assertj.core.api.Assertions.assertThat;

class TestJettyResponseListener
{
    @Test
    public void testExceedsLimit()
    {
        assertThat(exceedsLimit(0, 10, 100)).isFalse();
        assertThat(exceedsLimit(95, 10, 100)).isTrue();
        // content that reaches the limit exactly is within it
        assertThat(exceedsLimit(90, 10, 100)).isFalse();
        assertThat(exceedsLimit(91, 10, 100)).isTrue();
        // a limit near Long.MAX_VALUE, where adding the content to the bytes received would overflow
        assertThat(exceedsLimit(Long.MAX_VALUE - 10, 10, Long.MAX_VALUE)).isFalse();
        assertThat(exceedsLimit(Long.MAX_VALUE - 5, 10, Long.MAX_VALUE)).isTrue();
    }
}
