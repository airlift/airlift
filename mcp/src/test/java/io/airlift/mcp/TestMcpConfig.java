package io.airlift.mcp;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.airlift.configuration.testing.ConfigAssertions;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.airlift.configuration.testing.ConfigAssertions.assertFullMapping;
import static io.airlift.configuration.testing.ConfigAssertions.assertRecordedDefaults;
import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

public class TestMcpConfig
{
    @Test
    public void testDefaults()
    {
        assertRecordedDefaults(ConfigAssertions.recordDefaults(McpConfig.class)
                .setDefaultPageSize(25)
                .setDefaultSessionTimeout(new Duration(15, MINUTES))
                .setHttpGetEventsEnabled(true)
                .setEventStreamingTimeout(new Duration(5, MINUTES))
                .setCancellationCheckInterval(new Duration(1, SECONDS))
                .setMaxResumableMessages(100)
                .setMaxSessionCache(10000)
                .setResourceSubscriptionCachePeriod(new Duration(1, MINUTES))
                .setMaxRequestSize(DataSize.of(16, MEGABYTE))
                .setAllowedOrigins(ImmutableSet.of()));
    }

    @Test
    public void testExplicitPropertyMappings()
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("mcp.page-size", "2468")
                .put("mcp.session.timeout", "1d")
                .put("mcp.http-get-events.enabled", "false")
                .put("mcp.event-streaming.timeout", "456m")
                .put("mcp.cancellation.check-interval", "1h")
                .put("mcp.resumable-messages.max", "962")
                .put("mcp.session.cache.max-size", "10064")
                .put("mcp.resource-subscription.cache-period", "123m")
                .put("mcp.max-request-size", "3MB")
                .put("mcp.allowed-origins", "https://one.example.com,https://two.example.com")
                .build();

        McpConfig expected = new McpConfig()
                .setDefaultPageSize(2468)
                .setDefaultSessionTimeout(new Duration(1, DAYS))
                .setHttpGetEventsEnabled(false)
                .setEventStreamingTimeout(new Duration(456, MINUTES))
                .setCancellationCheckInterval(new Duration(1, HOURS))
                .setMaxResumableMessages(962)
                .setMaxSessionCache(10064)
                .setResourceSubscriptionCachePeriod(new Duration(123, MINUTES))
                .setMaxRequestSize(DataSize.of(3, MEGABYTE))
                .setAllowedOrigins(ImmutableSet.of("https://one.example.com", "https://two.example.com"));

        assertFullMapping(properties, expected);
    }

    @Test
    public void testAllowedOriginsValidation()
    {
        for (String origin : List.of("https://example.com", "http://localhost:8080", "http://[::1]:8080", "https://example.com:80", "vscode-webview://abc")) {
            assertThat(new McpConfig().setAllowedOrigins(ImmutableSet.of(origin)).isAllowedOriginsValid()).as(origin).isTrue();
        }
        for (String origin : List.of("https://example.com/", "https://Example.com", "https://example.com:443", "http://example.com:80", "example.com", "*", "null")) {
            assertThat(new McpConfig().setAllowedOrigins(ImmutableSet.of(origin)).isAllowedOriginsValid()).as(origin).isFalse();
        }
    }
}
