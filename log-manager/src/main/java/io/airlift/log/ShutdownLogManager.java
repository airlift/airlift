/*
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
package io.airlift.log;

import com.google.errorprone.annotations.concurrent.GuardedBy;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.LogManager;

/**
 * Keeps the log handlers installed while the application shuts down.
 * <p>
 * The JDK resets the log manager from its own shutdown hook, which removes and closes all
 * handlers. That hook runs concurrently with the application shutdown hooks, such as the one
 * that stops the Airlift lifecycle, so messages logged by {@code @PreDestroy} methods can be
 * lost. When the JDK shutdown hook resets this log manager, it first waits until every
 * {@link #deferShutdownReset() deferral} is closed. A reset from any other thread is not deferred.
 * Root handlers that the JDK would create lazily from its logging configuration are not created
 * once its shutdown hook starts, so only root handlers installed before shutdown are kept.
 * <p>
 * Only code that sees this same class can open a deferral, so a lifecycle in a plugin class loader
 * that loads its own copy of this class does not keep the handlers installed.
 * <p>
 * Enable it with {@code -Djava.util.logging.manager=io.airlift.log.ShutdownLogManager}.
 */
public final class ShutdownLogManager
        extends LogManager
{
    private static final String JDK_SHUTDOWN_HOOK_CLASS = "java.util.logging.LogManager$Cleaner";

    private final Object deferralsLock = new Object();
    @GuardedBy("deferralsLock")
    private int openDeferrals;

    /**
     * Defers the reset performed during JVM shutdown until the returned deferral is closed.
     * A deferral that is never closed keeps the JVM from exiting, and a deferral opened after the
     * JDK shutdown hook has finished waiting has no effect.
     */
    public ShutdownResetDeferral deferShutdownReset()
    {
        AtomicBoolean closed = new AtomicBoolean();
        ShutdownResetDeferral deferral = () -> {
            if (closed.compareAndSet(false, true)) {
                closeDeferral();
            }
        };
        // count the deferral only once it exists, so a failed allocation cannot leave it open
        openDeferral();
        return deferral;
    }

    @Override
    public void reset()
    {
        // a deferral holder resetting logging itself must not wait for its own deferral
        if (Thread.currentThread().getClass().getName().equals(JDK_SHUTDOWN_HOOK_CLASS)) {
            awaitDeferrals();
        }
        super.reset();
    }

    private void openDeferral()
    {
        synchronized (deferralsLock) {
            openDeferrals++;
        }
    }

    private void closeDeferral()
    {
        synchronized (deferralsLock) {
            openDeferrals--;
            if (openDeferrals == 0) {
                deferralsLock.notifyAll();
            }
        }
    }

    private void awaitDeferrals()
    {
        synchronized (deferralsLock) {
            while (openDeferrals > 0) {
                try {
                    deferralsLock.wait();
                }
                catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public interface ShutdownResetDeferral
            extends AutoCloseable
    {
        @Override
        void close();
    }
}
