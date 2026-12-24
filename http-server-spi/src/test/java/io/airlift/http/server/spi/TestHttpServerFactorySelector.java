package io.airlift.http.server.spi;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestHttpServerFactorySelector
{
    @Test
    public void testExplicitFactoryMatchesOrAcceptsUnset()
    {
        HttpServerFactory custom = customFactory("custom");
        assertThat(HttpServerFactorySelector.select(Optional.of(custom), null)).isSameAs(custom);
        assertThat(HttpServerFactorySelector.select(Optional.of(custom), " ")).isSameAs(custom);
        assertThat(HttpServerFactorySelector.select(Optional.of(custom), "CUSTOM")).isSameAs(custom);
    }

    @Test
    public void testExplicitFactoryConflictsWithConfiguredImplementation()
    {
        HttpServerFactory custom = customFactory("custom");
        assertThatThrownBy(() -> HttpServerFactorySelector.select(Optional.of(custom), "unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conflicts with configured http-server.implementation 'unknown'");
    }

    @Test
    public void testNoFactoryOnClasspathThrows()
    {
        assertThatThrownBy(() -> HttpServerFactorySelector.select(Optional.empty(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No HttpServerFactory implementations found");
    }

    private static HttpServerFactory customFactory(String name)
    {
        return new HttpServerFactory()
        {
            @Override
            public String getName()
            {
                return name;
            }

            @Override
            public HttpServerInstance create(HttpServerContext context)
            {
                throw new UnsupportedOperationException();
            }
        };
    }
}
