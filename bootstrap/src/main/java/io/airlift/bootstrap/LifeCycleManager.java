/*
 * Copyright 2010 Proofpoint, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.bootstrap;

import io.airlift.log.Logger;
import io.airlift.log.ShutdownLogManager;
import io.airlift.log.ShutdownLogManager.ShutdownResetDeferral;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.weakref.jmx.Managed;

import java.io.Closeable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogManager;

import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

/**
 * Manages PostConstruct and PreDestroy life cycles
 */
public final class LifeCycleManager
{
    private static final ShutdownResetDeferral NO_DEFERRAL = () -> {};

    private final String name;
    private final Logger log;
    private final AtomicReference<State> state = new AtomicReference<>(State.LATENT);
    private final ConcurrentWeakIdentitySet startedInstances = new ConcurrentWeakIdentitySet();
    private final Queue<Object> preDestroyInstances = new ConcurrentLinkedQueue<>();
    private final LifeCycleMethodsMap methodsMap;
    private final AtomicReference<Thread> shutdownHook = new AtomicReference<>();
    private final AtomicReference<ShutdownResetDeferral> shutdownResetDeferral = new AtomicReference<>(NO_DEFERRAL);

    /**
     * Provides a mechanism to handle exceptions raised from {@link PreDestroy} methods in
     * whatever way makes the most sense. Implementations should not raise exceptions of
     * their own
     */
    private interface LifeCycleStopFailureHandler
    {
        void handlePreDestroyException(Class<?> klass, Method method, Exception exception);
    }

    private enum State
    {
        LATENT,
        STARTING,
        STARTED,
        STOPPING,
        STOPPED,
    }

    /**
     * @param managedInstances list of objects that have life cycle annotations
     * @param methodsMap existing or new methods map
     * @throws LifeCycleStartException exceptions starting instances (depending on mode)
     */
    public LifeCycleManager(String name, List<Object> managedInstances, LifeCycleMethodsMap methodsMap)
            throws LifeCycleStartException
    {
        // Lifecycle gets its name from the bootstrap which makes both log to same logger
        this.name = requireNonNull(name, "name is null");
        this.log = Logger.get(name);
        this.methodsMap = (methodsMap != null) ? methodsMap : new LifeCycleMethodsMap();
        for (Object instance : managedInstances) {
            addInstance(instance);
        }
    }

    @Managed
    public long getPreDestroyInstancesCount()
    {
        return preDestroyInstances.size();
    }

    /**
     * Returns the number of pre-destroy instances
     *
     * @return qty
     */
    public int size()
    {
        return preDestroyInstances.size();
    }

    /**
     * Start the life cycle - all instances will have their {@link PostConstruct} method(s) called
     */
    public void start()
            throws LifeCycleStartException
    {
        if (!state.compareAndSet(State.LATENT, State.STARTING)) {
            throw new LifeCycleStartException("Lifecycle '%s' already starting".formatted(name));
        }

        Thread thread = new Thread(() -> {
            try {
                stop();
            }
            catch (Exception e) {
                log.error(e, "Failed while stopping lifecycle");
            }
        }, "cleanup");
        shutdownHook.set(thread);
        // keep logging available to PreDestroy methods that run during JVM shutdown
        if (LogManager.getLogManager() instanceof ShutdownLogManager logManager) {
            shutdownResetDeferral.set(logManager.deferShutdownReset());
        }
        // publish STARTED before registering the hook, so a hook that runs right away stops the lifecycle
        // and releases the deferral instead of skipping it
        state.set(State.STARTED);
        try {
            Runtime.getRuntime().addShutdownHook(thread);
        }
        catch (RuntimeException | Error e) {
            shutdownResetDeferral.getAndSet(NO_DEFERRAL).close();
            throw e;
        }

        if (!preDestroyInstances.isEmpty()) {
            log.debug("Lifecycle started with %d managed instance(s)", preDestroyInstances.size());
        }
    }

    /**
     * Stop the lifecycle - all instances will have their {@link PreDestroy} method(s) called
     * and any exceptions raised will be collected and thrown in a wrapped {@link LifeCycleStopException} as
     * suppressed exceptions. Those failures will not be logged and are the responsibility of the caller to
     * handle appropriately.
     *
     * @throws LifeCycleStopException If any failure occurs during the clean up process
     */
    @Managed
    public void stopWithoutFailureLogging()
            throws LifeCycleStopException
    {
        stopWithoutFailureLogging(false);
    }

    void stopAfterInitializationFailure()
            throws LifeCycleStopException
    {
        stopWithoutFailureLogging(true);
    }

    private void stopWithoutFailureLogging(boolean stopBeforeStarted)
            throws LifeCycleStopException
    {
        List<Exception> failures = new ArrayList<>();
        stop((_, _, exception) -> failures.add(exception), stopBeforeStarted);
        if (!failures.isEmpty()) {
            LifeCycleStopException stopException = new LifeCycleStopException();
            for (Exception e : failures) {
                stopException.addSuppressed(e);
            }
            throw stopException;
        }
    }

    /**
     * Stop the life cycle - all instances will have their {@link PreDestroy} method(s) called
     * and any exceptions raised will be immediately logged. If any such exceptions occur, a single
     * {@link LifeCycleStopException} will be raised at the end of processing which will <b>not</b>
     * contain any reference to exceptions already logged.
     *
     * @throws LifeCycleStopException If any failure occurs during the clean up process
     */
    @Managed
    public void stop()
            throws LifeCycleStopException
    {
        AtomicBoolean failure = new AtomicBoolean(false);
        stop((klass, method, exception) -> {
            failure.set(true);
            log.error(exception, "Exception in PreDestroy method %s::%s()", klass.getName(), method.getName());
        });

        if (failure.get()) {
            throw new LifeCycleStopException();
        }
    }

    /**
     * Stop the life cycle - all instances will have their {@link PreDestroy} method(s) called and any
     * exceptions raised will be passed to the provided {@link LifeCycleStopFailureHandler} to collect.
     */
    private void stop(LifeCycleStopFailureHandler handler)
    {
        stop(handler, false);
    }

    private void stop(LifeCycleStopFailureHandler handler, boolean stopBeforeStarted)
    {
        if (stopBeforeStarted) {
            State currentState;
            // Failed initialization can leave the manager in any nonterminal state. Claim cleanup
            // atomically while allowing another cleanup attempt to win the race.
            do {
                currentState = state.get();
                if ((currentState == State.STOPPING) || (currentState == State.STOPPED)) {
                    return;
                }
            }
            while (!state.compareAndSet(currentState, State.STOPPING));
        }
        else if (!state.compareAndSet(State.STARTED, State.STOPPING)) {
            return;
        }

        // claim the deferral with the lifecycle, so a failing start() cannot release it while PreDestroy methods run
        ShutdownResetDeferral deferral = shutdownResetDeferral.getAndSet(NO_DEFERRAL);
        Thread thread = shutdownHook.getAndSet(null);
        if (thread != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(thread);
                // the JVM does not wait for a stop that began before shutdown, so logging must not wait for it either
                deferral.close();
            }
            catch (IllegalStateException ignored) {
            }
        }

        try {
            log.debug("Lifecycle '%s' stopping...", name);

            for (Object obj : new ArrayList<>(preDestroyInstances).reversed()) {
                stopInstance(obj, handler);
            }

            state.set(State.STOPPED);
            if (!preDestroyInstances.isEmpty()) {
                log.debug("Lifecycle '%s' stopped with %d managed instance(s)", name, preDestroyInstances.size());
            }
        }
        finally {
            deferral.close();
        }
    }

    /**
     * Add an additional managed instance
     *
     * @param instance instance to add
     * @throws LifeCycleStartException errors during {@link PostConstruct} method invocation
     * @throws IllegalStateException if the life cycle has been stopped
     */
    public void addInstance(Object instance)
            throws LifeCycleStartException
    {
        State currentState = state.get();
        checkState((currentState != State.STOPPING) && (currentState != State.STOPPED), "Lifecycle '%s' is stopped", name);
        startInstance(instance);
    }

    private void stopInstance(Object obj, LifeCycleStopFailureHandler handler)
    {
        log.debug("Stopping %s", obj.getClass().getName());
        LifeCycleMethods methods = methodsMap.get(obj.getClass());
        for (Method preDestroy : methods.methodsFor(PreDestroy.class)) {
            log.debug("- invoke %s::%s()", preDestroy.getDeclaringClass().getName(), preDestroy.getName());
            try (ThreadContextClassLoader _ = new ThreadContextClassLoader(obj.getClass().getClassLoader())) {
                preDestroy.invoke(obj);
            }
            catch (Exception e) {
                handler.handlePreDestroyException(obj.getClass(), preDestroy, unwrapInvocationTargetException(e));
            }
        }
    }

    private void startInstance(Object obj)
            throws LifeCycleStartException
    {
        log.debug("Starting %s", obj.getClass().getName());
        LifeCycleMethods methods = methodsMap.get(obj.getClass());

        if (!methods.hasFor(PostConstruct.class) && !methods.hasFor(PreDestroy.class)) {
            // no need to track in startedInstances or managedInstances
            return;
        }

        // Guice can double provision instances (in particular with Optional binding).
        // Protect against calling post-construct and pre-destroy methods more than once
        if (!startedInstances.add(obj)) {
            return;
        }

        for (Method postConstruct : methods.methodsFor(PostConstruct.class)) {
            log.debug("- invoke %s::%s()", postConstruct.getDeclaringClass().getName(), postConstruct.getName());
            try {
                postConstruct.invoke(obj);
            }
            catch (Exception e) {
                LifeCycleStartException failure = new LifeCycleStartException(
                        "Exception in PostConstruct method %s::%s()".formatted(obj.getClass().getName(), postConstruct.getName()),
                        unwrapInvocationTargetException(e));
                stopInstance(obj, (Class<?> klass, Method method, Exception exception) -> {
                    String message = "Exception in PreDestroy method %1$s::%2$s() after PostConstruct failure in %1$s::%3$s()".formatted(klass.getName(), method.getName(), postConstruct.getName());
                    failure.addSuppressed(new RuntimeException(message, exception));
                });
                throw failure;
            }
        }

        if (methods.hasFor(PreDestroy.class)) {
            preDestroyInstances.add(obj);
        }
    }

    /**
     * Unwraps {@link InvocationTargetException} instances to their underlying cause, otherwise returns the provided Exception
     */
    private static Exception unwrapInvocationTargetException(Exception e)
    {
        return (e instanceof InvocationTargetException && e.getCause() instanceof Exception exception) ? exception : e;
    }

    static class ThreadContextClassLoader
            implements Closeable
    {
        private final ClassLoader originalThreadContextClassLoader;

        public ThreadContextClassLoader(ClassLoader newThreadContextClassLoader)
        {
            this.originalThreadContextClassLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(newThreadContextClassLoader);
        }

        @Override
        public void close()
        {
            Thread.currentThread().setContextClassLoader(originalThreadContextClassLoader);
        }
    }
}
