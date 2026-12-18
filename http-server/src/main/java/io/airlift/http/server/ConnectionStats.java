/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.server;

import io.airlift.http.server.netty.NettyConnectionStats;
import org.weakref.jmx.Managed;

import static java.util.Objects.requireNonNull;

public class ConnectionStats
{
    private final NettyConnectionStats connectionStats;

    public ConnectionStats(NettyConnectionStats connectionStats)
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
