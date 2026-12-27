package io.airlift.http.server.jetty;

import io.airlift.http.server.spi.ConnectionStatsSource;
import org.eclipse.jetty.io.ConnectionStatistics;

import static java.util.Objects.requireNonNull;

final class JettyConnectionStatsSource
        implements ConnectionStatsSource
{
    private final ConnectionStatistics stats;

    JettyConnectionStatsSource(ConnectionStatistics stats)
    {
        this.stats = requireNonNull(stats, "stats is null");
    }

    @Override
    public long getReceivedBytes()
    {
        return stats.getReceivedBytes();
    }

    @Override
    public long getSentBytes()
    {
        return stats.getSentBytes();
    }

    @Override
    public long getMaxConnectionDuration()
    {
        return stats.getConnectionDurationMax();
    }

    @Override
    public double getMeanConnectionDuration()
    {
        return stats.getConnectionDurationMean();
    }

    @Override
    public double getConnectionDurationStdDev()
    {
        return stats.getConnectionDurationStdDev();
    }

    @Override
    public long getTotalConnectionCount()
    {
        return stats.getConnectionsTotal();
    }

    @Override
    public long getOpenConnectionCount()
    {
        return stats.getConnections();
    }

    @Override
    public long getMaxOpenConnections()
    {
        return stats.getConnectionsMax();
    }

    @Override
    public long getReceivedMessageCount()
    {
        return stats.getReceivedMessages();
    }

    @Override
    public long getSentMessageCount()
    {
        return stats.getSentMessages();
    }
}
