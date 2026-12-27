package io.airlift.jaxrs;

import java.util.concurrent.ExecutorService;

@FunctionalInterface
public interface ManagedAsyncExecutorProvider
{
    ExecutorService getExecutorService();
}
