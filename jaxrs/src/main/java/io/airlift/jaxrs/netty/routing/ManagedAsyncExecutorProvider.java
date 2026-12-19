package io.airlift.jaxrs.netty.routing;

import java.util.concurrent.ExecutorService;

@FunctionalInterface
public interface ManagedAsyncExecutorProvider
{
    ExecutorService getExecutorService();
}
