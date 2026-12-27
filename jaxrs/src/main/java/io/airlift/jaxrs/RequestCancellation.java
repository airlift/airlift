package io.airlift.jaxrs;

import io.airlift.log.Logger;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static java.util.Objects.requireNonNull;

/**
 * Injectable via {@code @Context RequestCancellation}; completed with cancellation
 * when the underlying Netty channel closes before the response completes.
 */
public final class RequestCancellation
{
    private static final Logger log = Logger.get(RequestCancellation.class);

    private final CompletableFuture<Void> future;
    private final Executor listenerExecutor;

    public RequestCancellation(CompletableFuture<Void> future)
    {
        this(future, null);
    }

    public RequestCancellation(CompletableFuture<Void> future, Executor listenerExecutor)
    {
        this.future = requireNonNull(future, "future is null");
        this.listenerExecutor = listenerExecutor;
    }

    public boolean isCancelled()
    {
        return future.isCancelled();
    }

    public void onCancel(Runnable action)
    {
        requireNonNull(action, "action is null");
        future.whenComplete((_, _) -> {
            if (future.isCancelled()) {
                if (listenerExecutor != null) {
                    try {
                        listenerExecutor.execute(action);
                    }
                    catch (RejectedExecutionException e) {
                        log.debug(e, "Dropping request cancellation callback; executor rejected task");
                    }
                }
                else {
                    action.run();
                }
            }
        });
    }
}
