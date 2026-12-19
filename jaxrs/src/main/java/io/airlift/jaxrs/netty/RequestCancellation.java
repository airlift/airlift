package io.airlift.jaxrs.netty;

import java.util.concurrent.CompletableFuture;

import static java.util.Objects.requireNonNull;

/**
 * Injectable via {@code @Context RequestCancellation}; completed with cancellation
 * when the underlying Netty channel closes before the response completes.
 */
public final class RequestCancellation
{
    private final CompletableFuture<Void> future;

    public RequestCancellation(CompletableFuture<Void> future)
    {
        this.future = requireNonNull(future, "future is null");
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
                action.run();
            }
        });
    }
}
