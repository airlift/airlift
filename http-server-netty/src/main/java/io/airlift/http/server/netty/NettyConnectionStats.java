package io.airlift.http.server.netty;

import io.airlift.http.server.spi.ConnectionStatsSource;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import static java.lang.Math.sqrt;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@Sharable
public final class NettyConnectionStats
        extends ChannelDuplexHandler
        implements ConnectionStatsSource
{
    private static final AttributeKey<Long> OPENED_AT_NANOS = AttributeKey.valueOf("airlift.connectionOpenedAtNanos");

    private final LongAdder receivedBytes = new LongAdder();
    private final LongAdder sentBytes = new LongAdder();
    private final LongAdder receivedMessages = new LongAdder();
    private final LongAdder sentMessages = new LongAdder();
    private final LongAdder totalConnections = new LongAdder();
    private final AtomicLong openConnections = new AtomicLong();
    private final AtomicLong maxOpenConnections = new AtomicLong();

    private final Object durationLock = new Object();
    private long closedConnections;
    private long maxDurationMs;
    private double meanDurationMs;
    private double m2DurationMs;

    @Override
    public void channelActive(ChannelHandlerContext ctx)
            throws Exception
    {
        ctx.channel().attr(OPENED_AT_NANOS).set(System.nanoTime());
        totalConnections.increment();
        long current = openConnections.incrementAndGet();
        maxOpenConnections.accumulateAndGet(current, Math::max);
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx)
            throws Exception
    {
        openConnections.decrementAndGet();
        Long openedAt = ctx.channel().attr(OPENED_AT_NANOS).getAndSet(null);
        if (openedAt != null) {
            long durationMs = NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - openedAt));
            recordDuration(durationMs);
        }
        super.channelInactive(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg)
            throws Exception
    {
        int bytes = readableBytes(msg);
        if (bytes > 0) {
            receivedBytes.add(bytes);
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
            throws Exception
    {
        int bytes = readableBytes(msg);
        if (bytes > 0) {
            sentBytes.add(bytes);
        }
        super.write(ctx, msg, promise);
    }

    public void recordReceivedMessage()
    {
        receivedMessages.increment();
    }

    public void recordSentMessage()
    {
        sentMessages.increment();
    }

    private void recordDuration(long durationMs)
    {
        synchronized (durationLock) {
            closedConnections++;
            if (durationMs > maxDurationMs) {
                maxDurationMs = durationMs;
            }
            double delta = durationMs - meanDurationMs;
            meanDurationMs += delta / closedConnections;
            double delta2 = durationMs - meanDurationMs;
            m2DurationMs += delta * delta2;
        }
    }

    private static int readableBytes(Object msg)
    {
        if (msg instanceof ByteBuf buf) {
            return buf.readableBytes();
        }
        if (msg instanceof ByteBufHolder holder) {
            return holder.content().readableBytes();
        }
        return 0;
    }

    @Override
    public long getReceivedBytes()
    {
        return receivedBytes.sum();
    }

    @Override
    public long getSentBytes()
    {
        return sentBytes.sum();
    }

    @Override
    public long getMaxConnectionDuration()
    {
        synchronized (durationLock) {
            return maxDurationMs;
        }
    }

    @Override
    public double getMeanConnectionDuration()
    {
        synchronized (durationLock) {
            return meanDurationMs;
        }
    }

    @Override
    public double getConnectionDurationStdDev()
    {
        synchronized (durationLock) {
            if (closedConnections <= 1) {
                return 0.0;
            }
            return sqrt(m2DurationMs / closedConnections);
        }
    }

    @Override
    public long getTotalConnectionCount()
    {
        return totalConnections.sum();
    }

    @Override
    public long getOpenConnectionCount()
    {
        return openConnections.get();
    }

    @Override
    public long getMaxOpenConnections()
    {
        return maxOpenConnections.get();
    }

    @Override
    public long getReceivedMessageCount()
    {
        return receivedMessages.sum();
    }

    @Override
    public long getSentMessageCount()
    {
        return sentMessages.sum();
    }
}
