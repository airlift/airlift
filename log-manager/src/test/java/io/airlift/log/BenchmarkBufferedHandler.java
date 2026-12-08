package io.airlift.log;

import com.google.common.util.concurrent.RateLimiter;
import org.openjdk.jmh.annotations.AuxCounters;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.VerboseMode;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.ErrorManager;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;

import static java.util.logging.Level.INFO;

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
public class BenchmarkBufferedHandler
{
    private static final String FORMATTED_LINE = "2026-12-08T12:00:00.000Z\tINFO\tworker-1\tio.airlift.log.BenchmarkBufferedHandler\tRequest completed\n";
    private static final int FORMATTED_LINE_BYTES = FORMATTED_LINE.length();
    private static final String DROP_SUMMARY_LINE = "dropped\n";

    private BufferedHandler handler;
    private LogRecord record;
    private long consumedBytes;
    private final AtomicLong deliveredMessages = new AtomicLong();
    private long iterationStartDelivered;
    private long iterationStartDropped;
    private final AtomicBoolean iterationReported = new AtomicBoolean();

    @State(Scope.Thread)
    @AuxCounters(AuxCounters.Type.EVENTS)
    public static class DeliveryCounters
    {
        public long delivered;
        public long dropped;

        @TearDown(Level.Iteration)
        public void tearDown(BenchmarkBufferedHandler state)
        {
            if (state.iterationReported.compareAndSet(false, true)) {
                delivered = state.deliveredMessages.get() - state.iterationStartDelivered;
                dropped = state.handler.getDroppedMessages() - state.iterationStartDropped;
            }
        }
    }

    @Setup(Level.Trial)
    public void setup()
    {
        record = new LogRecord(INFO, "Request completed");
        record.setLoggerName(BenchmarkBufferedHandler.class.getName());
        deliveredMessages.set(0);

        MessageOutput output = new MessageOutput()
        {
            @Override
            public void writeMessage(byte[] message)
            {
                consumedBytes += message.length;
                if (message.length == FORMATTED_LINE_BYTES) {
                    deliveredMessages.setOpaque(deliveredMessages.getPlain() + 1);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        Formatter formatter = new Formatter()
        {
            @Override
            public String format(LogRecord record)
            {
                if (BufferedHandler.class.getName().equals(record.getLoggerName())) {
                    return DROP_SUMMARY_LINE;
                }
                return FORMATTED_LINE;
            }
        };

        handler = new BufferedHandler(
                output,
                formatter,
                _ -> "dropped\n",
                new ErrorManager(),
                RateLimiter.create(0.5),
                Duration.ofSeconds(10),
                512,
                1024);
        handler.initialize();
    }

    @Setup(Level.Iteration)
    public void setupIteration()
    {
        iterationStartDelivered = deliveredMessages.get();
        iterationStartDropped = handler.getDroppedMessages();
        iterationReported.set(false);
    }

    @TearDown(Level.Trial)
    public void tearDown()
    {
        handler.close();
        if (consumedBytes < 0) {
            throw new AssertionError("unreachable");
        }
    }

    @Benchmark
    @Threads(1)
    public void publishSingleThread(DeliveryCounters counters)
    {
        handler.publish(record);
    }

    @Benchmark
    @Threads(4)
    public void publishContended4Threads(DeliveryCounters counters)
    {
        handler.publish(record);
    }

    @Benchmark
    @Threads(1)
    public void publishBatch64AndFlush(DeliveryCounters counters)
            throws Exception
    {
        for (int i = 0; i < 64; i++) {
            handler.publish(record);
        }
        handler.requestFullFlush().get();
    }

    public static void main(String[] args)
            throws RunnerException
    {
        Options options = new OptionsBuilder()
                .verbosity(VerboseMode.NORMAL)
                .include(".*\\." + BenchmarkBufferedHandler.class.getSimpleName() + "\\..*")
                .addProfiler(GCProfiler.class)
                .build();

        new Runner(options).run();
    }
}
