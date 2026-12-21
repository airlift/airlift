package io.airlift.mcp;

import io.airlift.configuration.Config;
import io.airlift.configuration.ConfigDescription;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.airlift.units.MaxDataSize;
import io.airlift.units.MinDataSize;
import io.airlift.units.MinDuration;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;

public class McpConfig
{
    private int defaultPageSize = 25;
    private Duration defaultSessionTimeout = new Duration(15, MINUTES);
    private boolean httpGetEventsEnabled = true;
    private Duration eventStreamingTimeout = new Duration(5, MINUTES);
    private Duration cancellationCheckInterval = new Duration(1, SECONDS);
    private Duration resourceSubscriptionCachePeriod = new Duration(1, MINUTES);
    private int maxResumableMessages = 100;
    private int maxSessionCache = 10000;
    private DataSize maxRequestSize = DataSize.of(16, MEGABYTE);

    @Min(1)
    public int getDefaultPageSize()
    {
        return defaultPageSize;
    }

    @Config("mcp.page-size")
    public McpConfig setDefaultPageSize(int defaultPageSize)
    {
        this.defaultPageSize = defaultPageSize;
        return this;
    }

    @MinDuration("1ms")
    public Duration getDefaultSessionTimeout()
    {
        return defaultSessionTimeout;
    }

    @Config("mcp.session.timeout")
    public McpConfig setDefaultSessionTimeout(Duration defaultSessionTimeout)
    {
        this.defaultSessionTimeout = defaultSessionTimeout;
        return this;
    }

    public boolean isHttpGetEventsEnabled()
    {
        return httpGetEventsEnabled;
    }

    @Config("mcp.http-get-events.enabled")
    public McpConfig setHttpGetEventsEnabled(boolean httpGetEventsEnabled)
    {
        this.httpGetEventsEnabled = httpGetEventsEnabled;
        return this;
    }

    @MinDuration("1ms")
    public Duration getEventStreamingTimeout()
    {
        return eventStreamingTimeout;
    }

    @Config("mcp.event-streaming.timeout")
    public McpConfig setEventStreamingTimeout(Duration eventStreamingTimeout)
    {
        this.eventStreamingTimeout = eventStreamingTimeout;
        return this;
    }

    @MinDuration("1ms")
    public Duration getCancellationCheckInterval()
    {
        return cancellationCheckInterval;
    }

    @Config("mcp.cancellation.check-interval")
    public McpConfig setCancellationCheckInterval(Duration cancellationCheckInterval)
    {
        this.cancellationCheckInterval = cancellationCheckInterval;
        return this;
    }

    @Min(0)
    public int getMaxResumableMessages()
    {
        return maxResumableMessages;
    }

    @Config("mcp.resumable-messages.max")
    public McpConfig setMaxResumableMessages(int maxResumableMessages)
    {
        this.maxResumableMessages = maxResumableMessages;
        return this;
    }

    @Min(1)
    public int getMaxSessionCache()
    {
        return maxSessionCache;
    }

    @Config("mcp.session.cache.max-size")
    public McpConfig setMaxSessionCache(int maxSessionCache)
    {
        this.maxSessionCache = maxSessionCache;
        return this;
    }

    @MinDuration("1ms")
    public Duration getResourceSubscriptionCachePeriod()
    {
        return resourceSubscriptionCachePeriod;
    }

    @Config("mcp.resource-subscription.cache-period")
    public McpConfig setResourceSubscriptionCachePeriod(Duration resourceSubscriptionCachePeriod)
    {
        this.resourceSubscriptionCachePeriod = resourceSubscriptionCachePeriod;
        return this;
    }

    @NotNull
    @MinDataSize("1B")
    @MaxDataSize("1GB")
    public DataSize getMaxRequestSize()
    {
        return maxRequestSize;
    }

    @Config("mcp.max-request-size")
    @ConfigDescription("Maximum size of an MCP request body, which is held in memory")
    public McpConfig setMaxRequestSize(DataSize maxRequestSize)
    {
        this.maxRequestSize = maxRequestSize;
        return this;
    }
}
