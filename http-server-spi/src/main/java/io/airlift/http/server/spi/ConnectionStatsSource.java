package io.airlift.http.server.spi;

public interface ConnectionStatsSource
{
    long getReceivedBytes();

    long getSentBytes();

    long getMaxConnectionDuration();

    double getMeanConnectionDuration();

    double getConnectionDurationStdDev();

    long getTotalConnectionCount();

    long getOpenConnectionCount();

    long getMaxOpenConnections();

    long getReceivedMessageCount();

    long getSentMessageCount();
}
