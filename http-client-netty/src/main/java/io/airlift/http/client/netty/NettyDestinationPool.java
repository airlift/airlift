package io.airlift.http.client.netty;

import io.airlift.http.client.netty.NettyConnectionPool.ConnectionLease;
import io.airlift.http.client.netty.NettyConnectionPool.DestinationKey;
import io.airlift.http.client.netty.NettyConnectionPool.LeaseCallback;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.Math.max;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Per-destination lease accounting for pooled HTTP/1.1 keep-alive connections and multiplexed
 * HTTP/2 connections, including cold-burst HTTP/2 connect coalescing and immediate waiter cancellation.
 */
final class NettyDestinationPool
{
    private static final int H2_STREAMS_PER_CONNECTION_BEFORE_SCALE = 16;

    private final DestinationKey key;
    private final NettyChannelConnector connector;
    private final AtomicBoolean closed;
    private final int maxConnectionsPerServer;
    private final int h2MaxScaleConnections;
    private final int maxRequestsQueuedPerDestination;

    private final Object lock = new Object();
    private final Deque<Channel> idleH1Channels = new ArrayDeque<>();
    private final List<H2Connection> h2Connections = new ArrayList<>();
    private final Deque<CompletableFuture<ConnectionLease>> waiters = new ArrayDeque<>();
    private int totalConnections;
    private int activeH1Connections;
    private int pendingH2Connects;

    NettyDestinationPool(
            DestinationKey key,
            NettyChannelConnector connector,
            AtomicBoolean closed,
            int maxConnectionsPerServer,
            int h2MaxScaleConnections,
            int maxRequestsQueuedPerDestination)
    {
        this.key = key;
        this.connector = connector;
        this.closed = closed;
        this.maxConnectionsPerServer = maxConnectionsPerServer;
        this.h2MaxScaleConnections = h2MaxScaleConnections;
        this.maxRequestsQueuedPerDestination = maxRequestsQueuedPerDestination;
    }

    int activeCount()
    {
        synchronized (lock) {
            return activeH1Connections + h2Connections.size();
        }
    }

    int idleCount()
    {
        synchronized (lock) {
            return idleH1Channels.size();
        }
    }

    int queuedCount()
    {
        synchronized (lock) {
            return waiters.size();
        }
    }

    Runnable acquire(LeaseCallback callback)
    {
        ConnectionLease immediate = null;
        boolean warmUpExtraH2 = false;
        boolean shouldConnect = false;
        boolean countedAsPendingH2 = false;
        CompletableFuture<ConnectionLease> waiter = null;
        Throwable immediateError = null;

        synchronized (lock) {
            if (closed.get()) {
                immediateError = new IllegalStateException("HttpClient is closed");
            }
            else {
                if (key.http2Preferred()) {
                    H2Connection reusable = findAvailableH2Locked();
                    if (reusable != null) {
                        reusable.activeStreams++;
                        if (reusable.activeStreams >= H2_STREAMS_PER_CONNECTION_BEFORE_SCALE
                                && totalConnections < h2MaxScaleConnections) {
                            totalConnections++;
                            warmUpExtraH2 = true;
                        }
                        immediate = new H2Lease(this, reusable);
                    }
                }

                if (immediate == null) {
                    while (!idleH1Channels.isEmpty()) {
                        Channel ch = idleH1Channels.pollLast();
                        if (ch.isActive()) {
                            ch.attr(NettyConnectionPool.IN_POOL).set(Boolean.FALSE);
                            activeH1Connections++;
                            immediate = new H1Lease(this, ch);
                            break;
                        }
                        totalConnections = max(0, totalConnections - 1);
                    }
                }

                if (immediate == null) {
                    if (key.http2Preferred() && h2Connections.isEmpty() && pendingH2Connects > 0) {
                        if (waiters.size() >= maxRequestsQueuedPerDestination) {
                            immediateError = tooManyQueuedRequestsException();
                        }
                        else {
                            waiter = enqueueWaiterLocked();
                        }
                    }
                    else if (totalConnections < maxConnectionsPerServer) {
                        totalConnections++;
                        shouldConnect = true;
                        if (key.http2Preferred() && h2Connections.isEmpty()) {
                            pendingH2Connects++;
                            countedAsPendingH2 = true;
                        }
                    }
                    else if (waiters.size() >= maxRequestsQueuedPerDestination) {
                        immediateError = tooManyQueuedRequestsException();
                    }
                    else {
                        waiter = enqueueWaiterLocked();
                    }
                }
            }
        }

        if (immediateError != null) {
            callback.onLeaseFailed(immediateError);
            return () -> {};
        }
        if (warmUpExtraH2) {
            openConnection(false).whenComplete((extraLease, _) -> {
                if (extraLease != null) {
                    extraLease.release(true);
                }
            });
        }
        if (immediate != null) {
            callback.onLeaseAcquired(immediate);
            return () -> {};
        }
        CompletableFuture<ConnectionLease> pending = shouldConnect ? openConnection(countedAsPendingH2) : waiter;
        CompletableFuture<ConnectionLease> waiterToCancel = waiter;
        pending.whenComplete((lease, err) -> {
            if (err != null) {
                callback.onLeaseFailed(err);
            }
            else {
                callback.onLeaseAcquired(lease);
            }
        });
        if (waiterToCancel != null) {
            return () -> {
                if (waiterToCancel.cancel(false)) {
                    synchronized (lock) {
                        waiters.removeIf(entry -> entry == waiterToCancel);
                    }
                }
            };
        }
        return () -> pending.cancel(false);
    }

    private CompletableFuture<ConnectionLease> enqueueWaiterLocked()
    {
        CompletableFuture<ConnectionLease> waiter = new CompletableFuture<>();
        waiters.addLast(waiter);
        return waiter;
    }

    private RejectedExecutionException tooManyQueuedRequestsException()
    {
        return new RejectedExecutionException(
                "Max requests queued per destination %d exceeded for %s://%s:%d"
                        .formatted(maxRequestsQueuedPerDestination, key.scheme(), key.host(), key.port()));
    }

    private H2Connection findAvailableH2Locked()
    {
        H2Connection best = null;
        for (int i = h2Connections.size() - 1; i >= 0; i--) {
            H2Connection c = h2Connections.get(i);
            if (!c.isUsable()) {
                h2Connections.remove(i);
                continue;
            }
            if (c.activeStreams < c.maxConcurrentStreams) {
                if (best == null || c.activeStreams < best.activeStreams) {
                    best = c;
                }
            }
        }
        return best;
    }

    private CompletableFuture<ConnectionLease> openConnection(boolean countedAsPendingH2)
    {
        CompletableFuture<ConnectionLease> result = new CompletableFuture<>();
        AtomicBoolean pendingH2Released = new AtomicBoolean(!countedAsPendingH2);

        connector.connect(key, result, new NettyChannelConnector.ConnectCallback()
        {
            @Override
            public void onHttp1Ready(Channel channel, CompletableFuture<ConnectionLease> connectResult)
            {
                registerReadyH1(channel, connectResult, pendingH2Released);
            }

            @Override
            public void onHttp2Ready(Channel channel, CompletableFuture<ConnectionLease> connectResult)
            {
                registerReadyH2(channel, connectResult, pendingH2Released);
            }

            @Override
            public void onConnectFailure(Channel channel, Throwable cause, CompletableFuture<ConnectionLease> connectResult)
            {
                NettyDestinationPool.this.onConnectFailure(channel, cause, connectResult, pendingH2Released);
            }

            @Override
            public void onIdleOrInactiveH1(Channel channel)
            {
                evictIdleChannel(channel);
            }
        });
        return result;
    }

    private void registerReadyH2(Channel ch, CompletableFuture<ConnectionLease> result, AtomicBoolean pendingH2Released)
    {
        ch.attr(NettyConnectionPool.IS_HTTP2).set(Boolean.TRUE);
        ch.attr(NettyConnectionPool.IN_POOL).set(Boolean.FALSE);

        H2Connection h2 = new H2Connection(ch);
        DirectHttp2ClientHandler directH2 = ch.pipeline().get(DirectHttp2ClientHandler.class);
        if (directH2 != null) {
            directH2.setConnectionListeners(
                    maxStreams -> {
                        synchronized (lock) {
                            h2.maxConcurrentStreams = maxStreams;
                        }
                        dispatchWaiters();
                    },
                    () -> {
                        synchronized (lock) {
                            h2.goAway = true;
                            h2Connections.remove(h2);
                        }
                    });
        }
        ch.pipeline().addLast("h2-lifecycle", new ChannelInboundHandlerAdapter()
        {
            @Override
            public void channelInactive(ChannelHandlerContext ctx)
                    throws Exception
            {
                synchronized (lock) {
                    h2.closed = true;
                    boolean removed = h2Connections.remove(h2);
                    if (removed || !h2.connectionDecremented) {
                        h2.connectionDecremented = true;
                        totalConnections = max(0, totalConnections - 1);
                    }
                }
                dispatchWaiters();
                super.channelInactive(ctx);
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
            {
                ctx.close();
            }
        });

        long idleTimeoutMillis = connector.idleTimeoutMillis();
        if (idleTimeoutMillis > 0) {
            ch.pipeline().addFirst("h2-idle", new IdleStateHandler(0, 0, idleTimeoutMillis, MILLISECONDS)
            {
                @Override
                protected void channelIdle(ChannelHandlerContext ctx, IdleStateEvent evt)
                {
                    boolean closeNow;
                    synchronized (lock) {
                        closeNow = h2.activeStreams == 0;
                        if (closeNow) {
                            h2.closed = true;
                            h2Connections.remove(h2);
                        }
                    }
                    if (closeNow) {
                        ctx.close();
                    }
                }
            });
        }

        H2Lease lease;
        boolean decrementPending = pendingH2Released.compareAndSet(false, true);
        synchronized (lock) {
            if (decrementPending) {
                pendingH2Connects = max(0, pendingH2Connects - 1);
            }
            if (closed.get()) {
                totalConnections = max(0, totalConnections - 1);
                h2.connectionDecremented = true;
                ch.close();
                result.completeExceptionally(new IllegalStateException("HttpClient is closed"));
                return;
            }
            h2.activeStreams = 1;
            h2Connections.add(h2);
            lease = new H2Lease(this, h2);
        }
        if (!result.complete(lease)) {
            lease.release(true);
        }
        dispatchWaiters();
    }

    private void registerReadyH1(Channel ch, CompletableFuture<ConnectionLease> result, AtomicBoolean pendingH2Released)
    {
        ch.attr(NettyConnectionPool.IS_HTTP2).set(Boolean.FALSE);
        ch.attr(NettyConnectionPool.IN_POOL).set(Boolean.FALSE);

        H1Lease lease;
        boolean decrementPending = pendingH2Released.compareAndSet(false, true);
        synchronized (lock) {
            if (decrementPending) {
                pendingH2Connects = max(0, pendingH2Connects - 1);
            }
            if (closed.get()) {
                totalConnections = max(0, totalConnections - 1);
                ch.close();
                result.completeExceptionally(new IllegalStateException("HttpClient is closed"));
                return;
            }
            activeH1Connections++;
            lease = new H1Lease(this, ch);
        }
        if (!result.complete(lease)) {
            lease.release(true);
        }
        if (decrementPending) {
            dispatchWaiters();
        }
    }

    private void onConnectFailure(
            Channel ch,
            Throwable cause,
            CompletableFuture<ConnectionLease> result,
            AtomicBoolean pendingH2Released)
    {
        if (ch != null) {
            ch.close();
        }
        boolean decrementPending = pendingH2Released.compareAndSet(false, true);
        if (result.completeExceptionally(cause)) {
            synchronized (lock) {
                if (decrementPending) {
                    pendingH2Connects = max(0, pendingH2Connects - 1);
                }
                totalConnections = max(0, totalConnections - 1);
            }
            dispatchWaiters();
        }
        else if (decrementPending) {
            synchronized (lock) {
                pendingH2Connects = max(0, pendingH2Connects - 1);
            }
            dispatchWaiters();
        }
    }

    private void releaseH1(Channel ch, boolean reusable)
    {
        boolean shouldClose = !reusable || !ch.isActive() || closed.get();
        if (!shouldClose) {
            restoreAutoRead(ch);
        }
        CompletableFuture<ConnectionLease> nextWaiter = null;

        synchronized (lock) {
            activeH1Connections = max(0, activeH1Connections - 1);
            if (!shouldClose) {
                while (!waiters.isEmpty()) {
                    CompletableFuture<ConnectionLease> w = waiters.pollFirst();
                    if (!w.isDone()) {
                        nextWaiter = w;
                        activeH1Connections++;
                        break;
                    }
                }
                if (nextWaiter == null) {
                    ch.attr(NettyConnectionPool.IN_POOL).set(Boolean.TRUE);
                    idleH1Channels.addLast(ch);
                }
            }
            else {
                totalConnections = max(0, totalConnections - 1);
            }
        }

        if (nextWaiter != null) {
            H1Lease lease = new H1Lease(this, ch);
            if (!nextWaiter.complete(lease)) {
                lease.release(true);
            }
        }
        else if (shouldClose) {
            ch.close();
            dispatchWaiters();
        }
    }

    private static void restoreAutoRead(Channel ch)
    {
        if (!ch.config().isAutoRead()) {
            if (ch.eventLoop().inEventLoop()) {
                ch.config().setAutoRead(true);
            }
            else {
                ch.eventLoop().execute(() -> ch.config().setAutoRead(true));
            }
        }
    }

    private void releaseH2(H2Connection h2, boolean reusable)
    {
        boolean closeChannel = false;
        synchronized (lock) {
            h2.activeStreams = max(0, h2.activeStreams - 1);
            if (!reusable || !h2.isUsable()) {
                h2Connections.remove(h2);
                if (h2.activeStreams == 0) {
                    closeChannel = true;
                    h2.closed = true;
                }
            }
        }
        if (closeChannel) {
            h2.channel.close();
        }
        dispatchWaiters();
    }

    private void dispatchWaiters()
    {
        while (true) {
            CompletableFuture<ConnectionLease> waiter = null;
            ConnectionLease immediateLease = null;
            boolean openNew = false;
            boolean countedAsPendingH2 = false;

            synchronized (lock) {
                while (!waiters.isEmpty() && waiters.peekFirst().isDone()) {
                    waiters.pollFirst();
                }
                if (waiters.isEmpty() || closed.get()) {
                    return;
                }

                if (key.http2Preferred()) {
                    H2Connection h2 = findAvailableH2Locked();
                    if (h2 != null) {
                        waiter = waiters.pollFirst();
                        h2.activeStreams++;
                        immediateLease = new H2Lease(this, h2);
                    }
                }

                if (immediateLease == null) {
                    while (!idleH1Channels.isEmpty()) {
                        Channel ch = idleH1Channels.pollLast();
                        if (ch.isActive()) {
                            ch.attr(NettyConnectionPool.IN_POOL).set(Boolean.FALSE);
                            waiter = waiters.pollFirst();
                            activeH1Connections++;
                            immediateLease = new H1Lease(this, ch);
                            break;
                        }
                        totalConnections = max(0, totalConnections - 1);
                    }
                }

                if (immediateLease == null) {
                    if (key.http2Preferred() && h2Connections.isEmpty() && pendingH2Connects > 0) {
                        return;
                    }
                    if (totalConnections < maxConnectionsPerServer) {
                        waiter = waiters.pollFirst();
                        totalConnections++;
                        openNew = true;
                        if (key.http2Preferred() && h2Connections.isEmpty()) {
                            pendingH2Connects++;
                            countedAsPendingH2 = true;
                        }
                    }
                }
            }

            if (immediateLease != null) {
                if (!waiter.complete(immediateLease)) {
                    immediateLease.release(true);
                }
                continue;
            }
            if (openNew) {
                CompletableFuture<ConnectionLease> target = waiter;
                openConnection(countedAsPendingH2).whenComplete((lease, err) -> {
                    if (err != null) {
                        target.completeExceptionally(err);
                    }
                    else if (!target.complete(lease)) {
                        lease.release(true);
                    }
                });
                continue;
            }
            return;
        }
    }

    private void evictIdleChannel(Channel ch)
    {
        boolean removed;
        synchronized (lock) {
            removed = idleH1Channels.remove(ch);
            if (removed) {
                totalConnections = max(0, totalConnections - 1);
            }
        }
        if (removed) {
            ch.close();
        }
    }

    void close()
    {
        List<Channel> toClose = new ArrayList<>();
        List<CompletableFuture<ConnectionLease>> toFail = new ArrayList<>();
        synchronized (lock) {
            while (!idleH1Channels.isEmpty()) {
                toClose.add(idleH1Channels.pollFirst());
            }
            for (H2Connection h2 : h2Connections) {
                h2.closed = true;
                toClose.add(h2.channel);
            }
            h2Connections.clear();
            while (!waiters.isEmpty()) {
                toFail.add(waiters.pollFirst());
            }
            totalConnections = 0;
            pendingH2Connects = 0;
        }
        for (Channel ch : toClose) {
            ch.close();
        }
        IllegalStateException ex = new IllegalStateException("HttpClient is closed");
        for (CompletableFuture<ConnectionLease> f : toFail) {
            f.completeExceptionally(ex);
        }
    }

    private static final class H2Connection
    {
        final Channel channel;
        int activeStreams;
        int maxConcurrentStreams = 100;
        boolean goAway;
        boolean closed;
        boolean connectionDecremented;

        H2Connection(Channel channel)
        {
            this.channel = channel;
        }

        boolean isUsable()
        {
            return !closed && !goAway && channel.isActive();
        }
    }

    private static final class H1Lease
            implements ConnectionLease
    {
        private final NettyDestinationPool pool;
        private final Channel channel;
        private final AtomicBoolean released = new AtomicBoolean();

        H1Lease(NettyDestinationPool pool, Channel channel)
        {
            this.pool = pool;
            this.channel = channel;
        }

        @Override
        public Channel channel()
        {
            return channel;
        }

        @Override
        public boolean isHttp2()
        {
            return false;
        }

        @Override
        public void release(boolean reusable)
        {
            if (released.compareAndSet(false, true)) {
                pool.releaseH1(channel, reusable);
            }
        }
    }

    private static final class H2Lease
            implements ConnectionLease
    {
        private final NettyDestinationPool pool;
        private final H2Connection h2;
        private final AtomicBoolean released = new AtomicBoolean();

        H2Lease(NettyDestinationPool pool, H2Connection h2)
        {
            this.pool = pool;
            this.h2 = h2;
        }

        @Override
        public Channel channel()
        {
            return h2.channel;
        }

        @Override
        public boolean isHttp2()
        {
            return true;
        }

        @Override
        public void release(boolean reusable)
        {
            if (released.compareAndSet(false, true)) {
                pool.releaseH2(h2, reusable);
            }
        }
    }
}
