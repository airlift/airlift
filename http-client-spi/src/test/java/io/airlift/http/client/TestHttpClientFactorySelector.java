package io.airlift.http.client;

import io.airlift.http.client.spi.HttpClientContext;
import io.airlift.http.client.spi.HttpClientFactory;
import io.airlift.http.client.spi.HttpClientFactorySelector;
import io.airlift.http.client.testing.TestingHttpClient;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestHttpClientFactorySelector
{
    @Test
    public void testExplicitFactoryWins()
    {
        HttpClientFactory custom = new HttpClientFactory()
        {
            @Override
            public String getName()
            {
                return "custom";
            }

            @Override
            public HttpClient create(HttpClientContext context)
            {
                return new TestingHttpClient(_ -> null);
            }
        };
        assertThat(HttpClientFactorySelector.select(Optional.of(custom), null)).isSameAs(custom);
        assertThat(HttpClientFactorySelector.select(Optional.of(custom), " ")).isSameAs(custom);
        assertThat(HttpClientFactorySelector.select(Optional.of(custom), "CUSTOM")).isSameAs(custom);
    }

    @Test
    public void testExplicitFactoryConflictsWithConfiguredImplementation()
    {
        HttpClientFactory custom = new HttpClientFactory()
        {
            @Override
            public String getName()
            {
                return "custom";
            }

            @Override
            public HttpClient create(HttpClientContext context)
            {
                return new TestingHttpClient(_ -> null);
            }
        };
        assertThatThrownBy(() -> HttpClientFactorySelector.select(Optional.of(custom), "unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conflicts with configured http-client.implementation 'unknown'");
    }

    @Test
    public void testNoFactoryOnClasspathThrows()
    {
        assertThatThrownBy(() -> HttpClientFactorySelector.select(Optional.empty(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No HttpClientFactory implementations found");
    }
}
