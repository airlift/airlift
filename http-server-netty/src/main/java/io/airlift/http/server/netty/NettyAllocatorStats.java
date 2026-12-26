package io.airlift.http.server.netty;

import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocatorMetric;
import org.weakref.jmx.Managed;

public final class NettyAllocatorStats
{
    private final PooledByteBufAllocatorMetric metric = PooledByteBufAllocator.DEFAULT.metric();

    @Managed
    public long getUsedDirectMemory()
    {
        return metric.usedDirectMemory();
    }

    @Managed
    public long getUsedHeapMemory()
    {
        return metric.usedHeapMemory();
    }

    @Managed
    public long getPinnedDirectMemory()
    {
        return PooledByteBufAllocator.DEFAULT.pinnedDirectMemory();
    }

    @Managed
    public long getPinnedHeapMemory()
    {
        return PooledByteBufAllocator.DEFAULT.pinnedHeapMemory();
    }

    @Managed
    public int getNumDirectArenas()
    {
        return metric.numDirectArenas();
    }

    @Managed
    public int getNumHeapArenas()
    {
        return metric.numHeapArenas();
    }

    @Managed
    public int getNumThreadLocalCaches()
    {
        return metric.numThreadLocalCaches();
    }
}
