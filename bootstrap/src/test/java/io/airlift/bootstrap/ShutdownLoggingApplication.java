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
package io.airlift.bootstrap;

import com.google.inject.Module;
import io.airlift.log.Logger;
import jakarta.annotation.PreDestroy;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Handler;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

public final class ShutdownLoggingApplication
{
    private static final Logger log = Logger.get(ShutdownLoggingApplication.class);
    private static final CountDownLatch stopEntered = new CountDownLatch(1);

    private ShutdownLoggingApplication() {}

    public static void main(String[] args)
            throws Exception
    {
        Mode mode = Mode.valueOf(args[0]);
        Module module = switch (mode) {
            case SLOW_STOP, SLOW_STOP_FROM_APPLICATION_HOOK -> binder -> binder.bind(SlowStop.class).asEagerSingleton();
            case STUCK_STOP_THEN_EXIT -> binder -> binder.bind(StuckStop.class).asEagerSingleton();
            case RESET_DURING_STOP -> binder -> binder.bind(ResetDuringStop.class).asEagerSingleton();
        };
        LifeCycleManager lifeCycleManager = new Bootstrap(module)
                .quiet()
                .initialize()
                .getInstance(LifeCycleManager.class);
        java.util.logging.Logger.getLogger("").addHandler(new ClosingMarkerHandler());
        if (mode == Mode.SLOW_STOP_FROM_APPLICATION_HOOK) {
            // races the lifecycle's own shutdown hook, like servers that stop the lifecycle from their own hook
            Runtime.getRuntime().addShutdownHook(new Thread(lifeCycleManager::stop));
        }
        log.info("Application started");

        if (mode == Mode.STUCK_STOP_THEN_EXIT) {
            // like a server that gives up on a graceful stop after a timeout
            Thread stopper = new Thread(lifeCycleManager::stop);
            stopper.setDaemon(true);
            stopper.start();
            stopEntered.await();
            System.exit(0);
        }
        Thread.currentThread().join();
    }

    private static class ClosingMarkerHandler
            extends Handler
    {
        @Override
        public void publish(LogRecord record) {}

        @Override
        public void flush() {}

        @Override
        public void close()
        {
            // System.err is redirected to the log, which is being reset
            new PrintStream(new FileOutputStream(FileDescriptor.err), true).println("Handlers closed");
        }
    }

    public enum Mode
    {
        SLOW_STOP,
        SLOW_STOP_FROM_APPLICATION_HOOK,
        STUCK_STOP_THEN_EXIT,
        RESET_DURING_STOP,
    }

    public static class SlowStop
    {
        @PreDestroy
        public void stop()
                throws InterruptedException
        {
            // give the JDK log manager shutdown hook time to reset logging first
            MILLISECONDS.sleep(500);
            log.info("Application stopped");
        }
    }

    public static class StuckStop
    {
        @PreDestroy
        public void stop()
                throws InterruptedException
        {
            stopEntered.countDown();
            new CountDownLatch(1).await();
        }
    }

    public static class ResetDuringStop
    {
        @PreDestroy
        public void stop()
        {
            LogManager.getLogManager().reset();
        }
    }
}
