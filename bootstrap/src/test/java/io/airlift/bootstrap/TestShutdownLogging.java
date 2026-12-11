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

import io.airlift.bootstrap.ShutdownLoggingApplication.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static io.airlift.bootstrap.ShutdownLoggingApplication.Mode.RESET_DURING_STOP;
import static io.airlift.bootstrap.ShutdownLoggingApplication.Mode.SLOW_STOP;
import static io.airlift.bootstrap.ShutdownLoggingApplication.Mode.SLOW_STOP_FROM_APPLICATION_HOOK;
import static io.airlift.bootstrap.ShutdownLoggingApplication.Mode.STUCK_STOP_THEN_EXIT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.condition.OS.WINDOWS;

@DisabledOnOs(value = WINDOWS, disabledReason = "ProcessHandle.destroy() does not send SIGTERM on Windows")
public class TestShutdownLogging
{
    private static final int SIGTERM_EXIT_CODE = 143;

    @Test
    public void testPreDestroyLogsReachHandlersAfterSigterm()
            throws IOException, InterruptedException
    {
        ApplicationResult result = runApplication(SLOW_STOP, true);

        assertThat(result.exitCode()).isEqualTo(SIGTERM_EXIT_CODE);
        assertStoppedBeforeHandlersClosed(result.output());
    }

    @Test
    public void testPreDestroyLogsReachHandlersWhenApplicationHookRacesLifecycleHook()
            throws IOException, InterruptedException
    {
        ApplicationResult result = runApplication(SLOW_STOP_FROM_APPLICATION_HOOK, true);

        assertThat(result.exitCode()).isEqualTo(SIGTERM_EXIT_CODE);
        assertStoppedBeforeHandlersClosed(result.output());
    }

    @Test
    public void testStuckStopStartedBeforeShutdownDoesNotBlockExit()
            throws IOException, InterruptedException
    {
        assertThat(runApplication(STUCK_STOP_THEN_EXIT, false).exitCode()).isEqualTo(0);
    }

    @Test
    public void testResetDuringStopDoesNotBlockExit()
            throws IOException, InterruptedException
    {
        assertThat(runApplication(RESET_DURING_STOP, true).exitCode()).isEqualTo(SIGTERM_EXIT_CODE);
    }

    private static void assertStoppedBeforeHandlersClosed(List<String> output)
    {
        int stopped = indexOfLineEndingWith(output, "Application stopped");
        int handlersClosed = indexOfLineEndingWith(output, "Handlers closed");
        assertThat(stopped).isNotNegative();
        assertThat(handlersClosed).isGreaterThan(stopped);
    }

    private static int indexOfLineEndingWith(List<String> output, String suffix)
    {
        for (int i = 0; i < output.size(); i++) {
            if (output.get(i).endsWith(suffix)) {
                return i;
            }
        }
        return -1;
    }

    private static ApplicationResult runApplication(Mode mode, boolean sigtermWhenStarted)
            throws IOException, InterruptedException
    {
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.util.logging.manager=io.airlift.log.ShutdownLogManager",
                "-cp",
                System.getProperty("java.class.path"),
                ShutdownLoggingApplication.class.getName(),
                mode.name())
                .redirectErrorStream(true)
                .start();
        // a hung child would otherwise block the output read below forever
        CompletableFuture.delayedExecutor(30, SECONDS).execute(process::destroyForcibly);

        List<String> output = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.add(line);
                if (sigtermWhenStarted && line.endsWith("Application started")) {
                    process.toHandle().destroy();
                }
            }
            return new ApplicationResult(process.waitFor(), output);
        }
        finally {
            process.destroyForcibly();
        }
    }

    private record ApplicationResult(int exitCode, List<String> output) {}
}
