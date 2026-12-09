package io.airlift.stats;

import com.google.common.base.Ticker;
import io.airlift.stats.Distribution.DistributionSnapshot;
import io.airlift.stats.ExponentialHistogram.ExponentialHistogramSnapshot;
import jakarta.annotation.Nullable;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.util.Optional;

import static com.google.common.base.Ticker.systemTicker;
import static io.airlift.stats.StatsBackend.AIRLIFT;
import static java.util.Objects.requireNonNull;

public class DistributionStat
{
    @Nullable
    private final Distribution oneMinute;
    @Nullable
    private final Distribution fiveMinutes;
    @Nullable
    private final Distribution fifteenMinutes;
    private final Distribution allTime;

    public DistributionStat()
    {
        this(systemTicker());
    }

    DistributionStat(Ticker ticker)
    {
        if (StatsBackendFactory.getBackend() == AIRLIFT) {
            oneMinute = new Distribution(DecayConfig.oneMinute(ticker));
            fiveMinutes = new Distribution(DecayConfig.fiveMinutes(ticker));
            fifteenMinutes = new Distribution(DecayConfig.fifteenMinutes(ticker));
        }
        else {
            oneMinute = null;
            fiveMinutes = null;
            fifteenMinutes = null;
        }
        allTime = new Distribution(ticker);
    }

    public void add(long value)
    {
        add(value, 1);
    }

    public void add(long value, long count)
    {
        if (oneMinute != null && fiveMinutes != null && fifteenMinutes != null) {
            // all three windows decay on the system ticker, so read the clock once
            long nowInSeconds = oneMinute.nowInSeconds();
            oneMinute.add(value, count, nowInSeconds);
            fiveMinutes.add(value, count, nowInSeconds);
            fifteenMinutes.add(value, count, nowInSeconds);
        }
        allTime.add(value, count);
    }

    @Managed
    @Nested
    @Nullable
    public Distribution getOneMinute()
    {
        return oneMinute;
    }

    @Managed
    @Nested
    @Nullable
    public Distribution getFiveMinutes()
    {
        return fiveMinutes;
    }

    @Managed
    @Nested
    @Nullable
    public Distribution getFifteenMinutes()
    {
        return fifteenMinutes;
    }

    @Managed
    @Nested
    public Distribution getAllTime()
    {
        return allTime;
    }

    public DistributionStatSnapshot snapshot()
    {
        return new DistributionStatSnapshot(
                oneMinute == null ? null : oneMinute.snapshot(),
                fiveMinutes == null ? null : fiveMinutes.snapshot(),
                fifteenMinutes == null ? null : fifteenMinutes.snapshot(),
                getAllTime().snapshot());
    }

    public Optional<ExponentialHistogramSnapshot> exponentialHistogramSnapshot()
    {
        return getAllTime().exponentialHistogramSnapshot();
    }

    public Optional<TimedHistogramSnapshot> timedExponentialHistogramSnapshot()
    {
        return getAllTime().timedExponentialHistogramSnapshot();
    }

    public record DistributionStatSnapshot(
            @Nullable
            DistributionSnapshot oneMinute,
            @Nullable
            DistributionSnapshot fiveMinute,
            @Nullable
            DistributionSnapshot fifteenMinute,
            DistributionSnapshot allTime)
    {
        public DistributionStatSnapshot
        {
            requireNonNull(allTime, "allTime is null");
        }
    }
}
