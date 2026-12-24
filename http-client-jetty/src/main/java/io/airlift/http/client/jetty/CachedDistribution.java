package io.airlift.http.client.jetty;

import com.google.errorprone.annotations.ThreadSafe;
import io.airlift.stats.Distribution;

import java.util.function.Supplier;

@ThreadSafe
public class CachedDistribution
        extends io.airlift.http.client.spi.CachedDistribution
{
    public CachedDistribution(Supplier<Distribution> distributionSupplier)
    {
        super(distributionSupplier);
    }
}
