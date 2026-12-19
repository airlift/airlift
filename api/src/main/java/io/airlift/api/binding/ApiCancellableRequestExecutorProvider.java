package io.airlift.api.binding;

import io.airlift.jaxrs.netty.routing.ManagedAsyncExecutorProvider;
import io.opentelemetry.context.Context;

import java.util.concurrent.ExecutorService;

import static java.util.Objects.requireNonNull;

class ApiCancellableRequestExecutorProvider
        implements ManagedAsyncExecutorProvider
{
    private final ExecutorService executor;

    ApiCancellableRequestExecutorProvider(ExecutorService executor)
    {
        this.executor = Context.taskWrapping(requireNonNull(executor, "executor is null"));
    }

    @Override
    public ExecutorService getExecutorService()
    {
        return executor;
    }
}
