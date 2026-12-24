package io.airlift.jaxrs.netty.context;

import io.airlift.log.Logger;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.container.TimeoutHandler;
import jakarta.ws.rs.core.Response;

import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

public final class NettyAsyncResponse
        implements AsyncResponse
{
    @FunctionalInterface
    public interface AsyncCompletionHandler
    {
        void onResume(Object response, Throwable error, Consumer<Throwable> transportCompleted);
    }

    private static final Logger log = Logger.get(NettyAsyncResponse.class);

    private enum State
    {
        SUSPENDED,
        RESUMING,
        RESUMED,
        CANCELLING,
        CANCELLED,
    }

    private final EventExecutor scheduler;
    private final Executor timeoutExecutor;
    private final AsyncCompletionHandler completionHandler;
    private final AtomicReference<State> state = new AtomicReference<>(State.SUSPENDED);
    private final AtomicBoolean callbacksNotified = new AtomicBoolean();
    private final List<CompletionCallback> completionCallbacks = new CopyOnWriteArrayList<>();
    private final Object timeoutLock = new Object();
    private volatile TimeoutHandler timeoutHandler = asyncResponse -> asyncResponse.resume(new ServiceUnavailableException());
    private ScheduledFuture<?> timeoutTask;
    private long timeoutGeneration;

    public NettyAsyncResponse(EventExecutor scheduler, BiConsumer<Object, Throwable> completionConsumer)
    {
        this(scheduler, null, (response, error, transportCompleted) -> {
            try {
                completionConsumer.accept(response, error);
                transportCompleted.accept(error);
            }
            catch (Throwable t) {
                transportCompleted.accept(t);
                throw t;
            }
        });
        requireNonNull(completionConsumer, "completionConsumer is null");
    }

    public NettyAsyncResponse(EventExecutor scheduler, AsyncCompletionHandler completionHandler)
    {
        this(scheduler, null, completionHandler);
    }

    public NettyAsyncResponse(EventExecutor scheduler, Executor timeoutExecutor, AsyncCompletionHandler completionHandler)
    {
        this.scheduler = requireNonNull(scheduler, "scheduler is null");
        this.timeoutExecutor = timeoutExecutor;
        this.completionHandler = requireNonNull(completionHandler, "completionHandler is null");
    }

    @Override
    public boolean resume(Object response)
    {
        if (!state.compareAndSet(State.SUSPENDED, State.RESUMING)) {
            return false;
        }
        cancelTimeoutTask();
        try {
            completionHandler.onResume(response, null, outcome -> {
                state.set(State.RESUMED);
                notifyCompletionOnce(outcome);
            });
        }
        catch (Throwable t) {
            state.set(State.RESUMED);
            notifyCompletionOnce(t);
            throw t;
        }
        return true;
    }

    @Override
    public boolean resume(Throwable response)
    {
        requireNonNull(response, "response is null");
        if (!state.compareAndSet(State.SUSPENDED, State.RESUMING)) {
            return false;
        }
        cancelTimeoutTask();
        try {
            completionHandler.onResume(null, response, outcome -> {
                state.set(State.RESUMED);
                notifyCompletionOnce(outcome);
            });
        }
        catch (Throwable t) {
            state.set(State.RESUMED);
            notifyCompletionOnce(t);
            throw t;
        }
        return true;
    }

    @Override
    public boolean cancel()
    {
        return cancelWithResponse(Response.status(Response.Status.SERVICE_UNAVAILABLE).build());
    }

    @Override
    public boolean cancel(int retryAfter)
    {
        return cancelWithResponse(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .header(jakarta.ws.rs.core.HttpHeaders.RETRY_AFTER, retryAfter)
                .build());
    }

    @Override
    public boolean cancel(Date retryAfter)
    {
        return cancelWithResponse(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .header(jakarta.ws.rs.core.HttpHeaders.RETRY_AFTER, retryAfter)
                .build());
    }

    private boolean cancelWithResponse(Response response)
    {
        if (!state.compareAndSet(State.SUSPENDED, State.CANCELLING)) {
            State current = state.get();
            return current == State.CANCELLING || current == State.CANCELLED;
        }
        cancelTimeoutTask();
        try {
            completionHandler.onResume(response, null, outcome -> {
                state.set(State.CANCELLED);
                notifyCompletionOnce(outcome);
            });
        }
        catch (Throwable t) {
            state.set(State.CANCELLED);
            notifyCompletionOnce(t);
            throw t;
        }
        return true;
    }

    @Override
    public boolean isSuspended()
    {
        return state.get() == State.SUSPENDED;
    }

    @Override
    public boolean isCancelled()
    {
        State current = state.get();
        return current == State.CANCELLING || current == State.CANCELLED;
    }

    @Override
    public boolean isDone()
    {
        State current = state.get();
        return current == State.RESUMED || current == State.CANCELLED;
    }

    @Override
    public boolean setTimeout(long time, TimeUnit unit)
    {
        synchronized (timeoutLock) {
            if (!isSuspended()) {
                return false;
            }
            long generation = ++timeoutGeneration;
            if (timeoutTask != null) {
                timeoutTask.cancel(false);
                timeoutTask = null;
            }
            if (time <= 0) {
                return true;
            }
            timeoutTask = scheduler.schedule(() -> {
                if (timeoutExecutor != null) {
                    timeoutExecutor.execute(() -> onTimeoutFired(generation));
                }
                else {
                    onTimeoutFired(generation);
                }
            }, time, unit);
            return true;
        }
    }

    private void onTimeoutFired(long generation)
    {
        TimeoutHandler handler;
        synchronized (timeoutLock) {
            if (!isSuspended() || timeoutGeneration != generation) {
                return;
            }
            handler = this.timeoutHandler;
        }
        handler.handleTimeout(this);
        synchronized (timeoutLock) {
            if (isSuspended() && timeoutGeneration == generation) {
                resume(new ServiceUnavailableException());
            }
        }
    }

    @Override
    public void setTimeoutHandler(TimeoutHandler handler)
    {
        this.timeoutHandler = requireNonNull(handler, "handler is null");
    }

    @Override
    public Collection<Class<?>> register(Class<?> callback)
    {
        requireNonNull(callback, "callback is null");
        if (!CompletionCallback.class.isAssignableFrom(callback)) {
            return List.of();
        }
        try {
            Object instance = callback.getDeclaredConstructor().newInstance();
            return register(instance);
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Failed to instantiate AsyncResponse callback: " + callback.getName(), e);
        }
    }

    @Override
    public Map<Class<?>, Collection<Class<?>>> register(Class<?> callback, Class<?>... callbacks)
    {
        Map<Class<?>, Collection<Class<?>>> results = new LinkedHashMap<>();
        results.put(callback, register(callback));
        if (callbacks != null) {
            for (Class<?> other : callbacks) {
                results.put(other, register(other));
            }
        }
        return results;
    }

    @Override
    public Collection<Class<?>> register(Object callback)
    {
        requireNonNull(callback, "callback is null");
        if (callback instanceof CompletionCallback cc) {
            completionCallbacks.add(cc);
            return List.of(CompletionCallback.class);
        }
        return List.of();
    }

    @Override
    public Map<Class<?>, Collection<Class<?>>> register(Object callback, Object... callbacks)
    {
        Map<Class<?>, Collection<Class<?>>> results = new LinkedHashMap<>();
        results.put(callback.getClass(), register(callback));
        if (callbacks != null) {
            for (Object other : callbacks) {
                results.put(other.getClass(), register(other));
            }
        }
        return results;
    }

    private void cancelTimeoutTask()
    {
        synchronized (timeoutLock) {
            timeoutGeneration++;
            if (timeoutTask != null) {
                timeoutTask.cancel(false);
                timeoutTask = null;
            }
        }
    }

    private void notifyCompletionOnce(Throwable throwable)
    {
        if (!callbacksNotified.compareAndSet(false, true)) {
            return;
        }
        for (CompletionCallback callback : completionCallbacks) {
            try {
                callback.onComplete(throwable);
            }
            catch (Throwable t) {
                log.warn(t, "CompletionCallback %s threw an exception", callback.getClass().getName());
            }
        }
    }
}
