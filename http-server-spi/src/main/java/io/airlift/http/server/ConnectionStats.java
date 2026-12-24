package io.airlift.http.server;

import io.airlift.http.server.spi.ConnectionStatsSource;
import org.weakref.jmx.Managed;

import static java.util.Objects.requireNonNull;

public class ConnectionStats
{
    private final ConnectionStatsSource connectionStats;

    public ConnectionStats(ConnectionStatsSource connectionStats)
    {
        this.connectionStats = requireNonNull(connectionStats, "connectionStats is null");
    }

    @Managed(description = "total number of bytes received by all connections")
    public long getReceivedBytes()
    {
        return connectionStats.getReceivedBytes();
    }

    @Managed(description = "total number of bytes sent by all connections")
    public long getSentBytes()
    {
        return connectionStats.getSentBytes();
    }

    @Managed(description = "max connection duration (ms)")
    public long getMaxConnectionDuration()
    {
        return connectionStats.getMaxConnectionDuration();
    }

    @Managed(description = "mean connection duration (ms)")
    public double getMeanConnectionDuration()
    {
        return connectionStats.getMeanConnectionDuration();
    }

    @Managed(description = "standard deviation of connection duration")
    public double getConnectionDurationStdDev()
    {
        return connectionStats.getConnectionDurationStdDev();
    }

    @Managed(description = "total number of connections opened")
    public long getTotalConnectionCount()
    {
        return connectionStats.getTotalConnectionCount();
    }

    @Managed(description = "number of open connections")
    public long getOpenConnectionCount()
    {
        return connectionStats.getOpenConnectionCount();
    }

    @Managed(description = "max number of open connections")
    public long getMaxOpenConnections()
    {
        return connectionStats.getMaxOpenConnections();
    }

    @Managed(description = "total number of messages received")
    public long getReceivedMessageCount()
    {
        return connectionStats.getReceivedMessageCount();
    }

    @Managed(description = "total number of messages sent")
    public long getSentMessageCount()
    {
        return connectionStats.getSentMessageCount();
    }
}
