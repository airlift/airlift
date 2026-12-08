package io.airlift.log;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.RateLimiter;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.VerboseMode;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.logging.ErrorManager;
import java.util.logging.LogRecord;

import static java.util.logging.Level.INFO;

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
public class BenchmarkLogFormatters
{
    private StaticFormatter staticFormatter;
    private StaticFormatter coloredStaticFormatter;
    private JsonFormatter jsonFormatter;
    private BufferedHandler staticHandler;
    private BufferedHandler jsonHandler;
    private LogRecord record;
    private long consumedBytes;

    @Setup(Level.Trial)
    public void setup()
    {
        record = new LogRecord(INFO, "Request completed in 12 ms for /v1/query");
        record.setLoggerName(BenchmarkLogFormatters.class.getName());
        record.setInstant(Instant.parse("2026-12-08T12:00:00.123456Z"));

        staticFormatter = new StaticFormatter(ImmutableMap.of("env", "prod"), false);
        coloredStaticFormatter = new StaticFormatter(ImmutableMap.of("env", "prod"), true);
        jsonFormatter = new JsonFormatter(ImmutableMap.of("env", "prod"));

        MessageOutput sink = new MessageOutput()
        {
            @Override
            public void writeMessage(byte[] message)
            {
                consumedBytes += message.length;
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        staticHandler = new BufferedHandler(sink, staticFormatter, _ -> "dropped\n", new ErrorManager(), RateLimiter.create(0.5), Duration.ofSeconds(10), 512, 1024);
        staticHandler.initialize();
        jsonHandler = new BufferedHandler(sink, jsonFormatter, _ -> "dropped\n", new ErrorManager(), RateLimiter.create(0.5), Duration.ofSeconds(10), 512, 1024);
        jsonHandler.initialize();
    }

    @TearDown(Level.Trial)
    public void tearDown()
    {
        staticHandler.close();
        jsonHandler.close();
        if (consumedBytes < 0) {
            throw new AssertionError("unreachable");
        }
    }

    @Benchmark
    public String staticFormat()
    {
        return staticFormatter.format(record);
    }

    @Benchmark
    public String staticFormatColored()
    {
        return coloredStaticFormatter.format(record);
    }

    @Benchmark
    public String jsonFormat()
    {
        return jsonFormatter.format(record);
    }

    @Benchmark
    public void bufferedPublishStatic()
    {
        staticHandler.publish(record);
    }

    @Benchmark
    public void bufferedPublishJson()
    {
        jsonHandler.publish(record);
    }

    public static void main(String[] args)
            throws RunnerException
    {
        Options options = new OptionsBuilder()
                .verbosity(VerboseMode.NORMAL)
                .include(".*\\." + BenchmarkLogFormatters.class.getSimpleName() + "\\..*")
                .addProfiler(GCProfiler.class)
                .build();

        new Runner(options).run();
    }
}
