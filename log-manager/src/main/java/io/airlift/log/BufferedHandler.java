package io.airlift.log;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.ImmutableMultiset;
import com.google.common.collect.Multiset;
import com.google.common.math.IntMath;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.RateLimiter;
import com.google.common.util.concurrent.SettableFuture;
import com.google.errorprone.annotations.ThreadSafe;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import jakarta.annotation.Nullable;
import org.weakref.jmx.Managed;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.ErrorManager;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.util.concurrent.Futures.nonCancellationPropagating;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static java.util.logging.ErrorManager.CLOSE_FAILURE;
import static java.util.logging.ErrorManager.FLUSH_FAILURE;
import static java.util.logging.ErrorManager.FORMAT_FAILURE;
import static java.util.logging.ErrorManager.GENERIC_FAILURE;
import static java.util.logging.ErrorManager.WRITE_FAILURE;
import static java.util.stream.Collectors.joining;

@ThreadSafe
public class BufferedHandler
        extends Handler
{
    public interface DropSummaryFormatter
    {
        String formatDropSummary(Multiset<String> dropCountBySource);
    }

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final int MAX_DRAIN_BATCH_SIZE = 512;

    private final MessageAndSource terminalMessage = new MessageAndSource(EMPTY_BYTES, "", SettableFuture.create());
    private final ExecutorService bufferDrainExecutor = newSingleThreadExecutor(daemonThreadsNamed("log-buffer-drainer"));
    private final AtomicBoolean initialized = new AtomicBoolean();
    private final AtomicBoolean inputClosed = new AtomicBoolean();
    private final AtomicLong droppedMessages = new AtomicLong();

    private final MessageOutput messageOutput;
    private final DropSummaryFormatter dropSummaryFormatter;
    private final RateLimiter errorRetryLimiter;
    private final Duration maxCloseTime;
    private final int messageFlushCount;

    // queueDrainLock guards queue, dropCountBySource, terminalMessageDequeued, flushedSignal, drainerThread, drainerWaiting, and batchEnd
    private final ReentrantLock queueDrainLock = new ReentrantLock();
    private final int maxBufferSize;
    @GuardedBy("queueDrainLock")
    private final Deque<MessageAndSource> queue;
    // Active drain batch slots [batchHead, batchEnd) remain eligible for FIFO eviction under queueDrainLock;
    // slot ownership is transferred via batchHead CAS so at most one thread reads and clears each index.
    private final MessageAndSource[] batch;
    private final AtomicInteger batchHead = new AtomicInteger();
    @GuardedBy("queueDrainLock")
    private int batchEnd;
    @GuardedBy("queueDrainLock")
    private final Multiset<String> dropCountBySource = HashMultiset.create();
    @GuardedBy("queueDrainLock")
    private boolean terminalMessageDequeued;
    // This field holds any pending flush signal set on the most recently dequeued message
    @Nullable
    @GuardedBy("queueDrainLock")
    private SettableFuture<Void> flushedSignal;
    @Nullable
    @GuardedBy("queueDrainLock")
    private Thread drainerThread;
    @GuardedBy("queueDrainLock")
    private boolean drainerWaiting;

    public BufferedHandler(MessageOutput messageOutput, Formatter formatter, ErrorManager errorManager)
    {
        this(messageOutput,
                formatter,
                BufferedHandler::defaultFormatDropSummary,
                errorManager,
                RateLimiter.create(0.5), // Throttle down to 1 retry every 2 seconds
                Duration.ofSeconds(10),
                512,
                1024);
    }

    public BufferedHandler(
            MessageOutput messageOutput,
            Formatter formatter,
            DropSummaryFormatter dropSummaryFormatter,
            ErrorManager errorManager,
            RateLimiter errorRetryLimiter,
            Duration maxCloseTime,
            int messageFlushCount,
            int maxBufferSize)
    {
        this.messageOutput = requireNonNull(messageOutput, "messageOutput is null");
        setFormatter(requireNonNull(formatter, "formatter is null"));
        this.dropSummaryFormatter = requireNonNull(dropSummaryFormatter, "dropSummaryFormatter is null");
        setErrorManager(requireNonNull(errorManager, "errorManager is null"));
        this.errorRetryLimiter = requireNonNull(errorRetryLimiter, "errorRetryLimiter is null");
        this.maxCloseTime = requireNonNull(maxCloseTime, "maxCloseTime is null");
        checkArgument(messageFlushCount > 0, "messageFlushCount must be greater than zero");
        this.messageFlushCount = messageFlushCount;
        checkArgument(maxBufferSize > 0, "maxBufferSize must be greater than zero");
        this.maxBufferSize = maxBufferSize;
        this.queue = new ArrayDeque<>(Math.min(maxBufferSize, 1024));
        this.batch = new MessageAndSource[Math.min(maxBufferSize, MAX_DRAIN_BATCH_SIZE)];
    }

    private static String defaultFormatDropSummary(Multiset<String> dropCountBySource)
    {
        return dropCountBySource.entrySet().stream()
                .sorted(comparing(Multiset.Entry::getElement))
                .map(entry -> "%s messages dropped: %s".formatted(entry.getElement(), entry.getCount()))
                .collect(joining("\n", "Log buffer dropped messages:\n", ""));
    }

    public void initialize()
    {
        if (!initialized.compareAndSet(false, true)) {
            return;
        }
        bufferDrainExecutor.execute(this::bufferDrainLoop);
    }

    private void bufferDrainLoop()
    {
        int flushCounter = 0;

        queueDrainLock.lock();
        try {
            drainerThread = Thread.currentThread();
        }
        finally {
            queueDrainLock.unlock();
        }

        while (!Thread.currentThread().isInterrupted()) {
            try {
                Multiset<String> dropSnapshot = ImmutableMultiset.of();
                int batchStart = 0;
                int batchCount = 0;
                MessageAndSource message = null;
                SettableFuture<Void> flushedSignal = null;
                boolean writeFailed = false;
                try {
                    // Extract work to do
                    while (true) {
                        boolean needsIdleFlush = false;
                        queueDrainLock.lock();
                        try {
                            drainerWaiting = false;

                            if (!dropCountBySource.isEmpty()) {
                                dropSnapshot = ImmutableMultiset.copyOf(dropCountBySource);
                                dropCountBySource.clear();
                            }

                            int head = batchHead.get();
                            if (head < batchEnd) {
                                // Continue draining surviving entries already staged in batch without moving them back and forth.
                                message = batch[head];
                                batch[head] = null;
                                head++;
                                if (head < batchEnd) {
                                    batchHead.set(head);
                                    batchStart = head;
                                    batchCount = batchEnd;
                                }
                                else {
                                    batchEnd = 0;
                                    batchHead.set(0);
                                }
                            }
                            else {
                                batchEnd = 0;
                                batchHead.set(0);

                                // Coalesce any leading flush markers (including consecutive flushes after an evicted flush)
                                // before dequeuing newer user records.
                                while (!terminalMessageDequeued && queue.peekFirst() != null && queue.peekFirst().flushSignal() != null) {
                                    queuePollFirst();
                                }

                                flushedSignal = this.flushedSignal;
                                this.flushedSignal = null;

                                // Always check if there are any messages (even if we have a drop snapshot or a pending flush signal)
                                // so we reserve at least one user record and cannot starve delivery under sustained overload.
                                if (!terminalMessageDequeued) {
                                    while (batchCount < batch.length) {
                                        MessageAndSource next = queue.peekFirst();
                                        if (next == null || next.flushSignal() != null) {
                                            break;
                                        }
                                        batch[batchCount++] = queue.pollFirst();
                                    }
                                    if (batchCount > 0) {
                                        // Reserve the first record immediately so overload during drop-summary writing cannot starve delivery.
                                        message = batch[0];
                                        batch[0] = null;
                                        if (batchCount > 1) {
                                            batchEnd = batchCount;
                                            batchHead.set(1);
                                            batchStart = 1;
                                        }
                                        else {
                                            batchCount = 0;
                                        }
                                    }
                                }
                            }

                            if (!dropSnapshot.isEmpty() || message != null || flushedSignal != null) {
                                // Work found
                                break;
                            }

                            if (flushCounter > 0) {
                                // Flush pending writes before going idle or exiting
                                needsIdleFlush = true;
                            }
                            else if (terminalMessageDequeued) {
                                // Graceful way to exit the drain loop (other than via interruption)
                                return;
                            }
                            else {
                                drainerWaiting = true;
                            }
                        }
                        finally {
                            queueDrainLock.unlock();
                        }

                        if (needsIdleFlush) {
                            flushMessageOutputSafe();
                            flushCounter = 0;
                            continue;
                        }

                        LockSupport.park(this);
                        if (Thread.interrupted()) {
                            throw new InterruptedException();
                        }
                    }
                    // For safety: dropSnapshot, message, and unsent batch entries will be requeued in the finally block if not explicitly cleared

                    // Dropped messages occurred before the current, and so drop snapshot need to be written first
                    if (!dropSnapshot.isEmpty()) {
                        if (!writeMessageOutputSafe(formatMessageBytes(createDropSummaryRecord(dropSnapshot)))) {
                            writeFailed = true;
                            errorRetryLimiter.acquire();
                            continue;
                        }
                        dropSnapshot = ImmutableMultiset.of();
                        flushCounter++;
                        if (flushedSignal == null && flushCounter >= messageFlushCount) {
                            flushMessageOutputSafe();
                            flushCounter = 0;
                        }
                    }

                    // Complete any pending flush (including an evicted flush marker) before writing newer messages,
                    // so a blocked write cannot delay a flush requested before those messages were published.
                    if (flushedSignal != null) {
                        flushMessageOutputSafe();
                        flushCounter = 0;
                        flushedSignal.set(null);
                        flushedSignal = null;
                    }

                    // Write reserved first message, then any remaining drained batch records;
                    // stop if a producer evicted from this batch so the drop summary is emitted before later records.
                    if (message != null) {
                        if (!writeMessageOutputSafe(message.logMessage())) {
                            writeFailed = true;
                            errorRetryLimiter.acquire();
                            continue;
                        }
                        message = null;
                        flushCounter++;
                        if (flushCounter >= messageFlushCount) {
                            flushMessageOutputSafe();
                            flushCounter = 0;
                        }
                    }

                    for (int expectedIndex = batchStart; expectedIndex < batchCount && !Thread.currentThread().isInterrupted(); expectedIndex++) {
                        if (!batchHead.compareAndSet(expectedIndex, expectedIndex + 1)) {
                            break;
                        }
                        MessageAndSource next = batch[expectedIndex];
                        batch[expectedIndex] = null;
                        if (!writeMessageOutputSafe(next.logMessage())) {
                            message = next;
                            writeFailed = true;
                            errorRetryLimiter.acquire();
                            break;
                        }
                        flushCounter++;
                        if (flushCounter >= messageFlushCount) {
                            flushMessageOutputSafe();
                            flushCounter = 0;
                        }
                    }
                }
                finally {
                    if (message != null || !dropSnapshot.isEmpty() || (batchHead.get() < batchCount && Thread.currentThread().isInterrupted())) {
                        // Return messages that failed or were not yet written
                        queueDrainLock.lock();
                        try {
                            int remainingHead = batchHead.get();
                            int remainingEnd = batchEnd;
                            batchEnd = 0;
                            batchHead.set(0);

                            if (terminalMessageDequeued) {
                                if (message != null) {
                                    recordDropLocked(message.sourceName());
                                }
                                for (int i = remainingHead; i < remainingEnd; i++) {
                                    recordDropLocked(batch[i].sourceName());
                                    batch[i] = null;
                                }
                            }
                            else {
                                // Unwritten batch records already counted against maxBufferSize, so they always fit back at the head of queue.
                                for (int i = remainingEnd - 1; i >= remainingHead; i--) {
                                    queue.addFirst(batch[i]);
                                    batch[i] = null;
                                }
                                if (message != null) {
                                    if (!dropCountBySource.isEmpty() || queue.size() >= maxBufferSize) {
                                        recordDropLocked(message.sourceName());
                                    }
                                    else {
                                        queue.addFirst(message);
                                    }
                                }
                            }

                            // Merge back dropped messages snapshot
                            for (Multiset.Entry<String> entry : dropSnapshot.entrySet()) {
                                addDropCountLocked(entry.getElement(), entry.getCount());
                            }
                        }
                        finally {
                            queueDrainLock.unlock();
                        }
                    }
                    // Ensure a message output is flushed and notify the initiators, if flush has been requested
                    if (flushedSignal != null) {
                        if (!writeFailed || flushCounter > 0) {
                            flushMessageOutputSafe();
                            flushCounter = 0;
                        }
                        flushedSignal.set(null);
                    }
                }
            }
            catch (LogFormatException e) {
                reportError(null, e, FORMAT_FAILURE);
            }
            catch (InterruptedException e) {
                reportError("Log draining thread interrupted, will exit!", e, GENERIC_FAILURE);
                Thread.currentThread().interrupt();
            }
            catch (Exception e) {
                reportError("Unexpected buffer drain loop exception", e, GENERIC_FAILURE);
            }
        }
    }

    @GuardedBy("queueDrainLock")
    private void addDropCountLocked(String source, int count)
    {
        dropCountBySource.setCount(source, IntMath.saturatedAdd(dropCountBySource.count(source), count));
    }

    @GuardedBy("queueDrainLock")
    private void recordDropLocked(String source)
    {
        addDropCountLocked(source, 1);
        droppedMessages.setOpaque(droppedMessages.getPlain() + 1);
    }

    /**
     * INVARIANT: Once {@link BufferedHandler#terminalMessage} has been dequeued, no further records will be dequeued.
     */
    @GuardedBy("queueDrainLock")
    @Nullable
    private MessageAndSource queuePollFirst()
    {
        checkState(queueDrainLock.isHeldByCurrentThread());
        if (terminalMessageDequeued) {
            return null;
        }

        MessageAndSource message = queue.pollFirst();
        if (message == null) {
            return null;
        }

        if (message.flushSignal != null) {
            if (this.flushedSignal == null) {
                this.flushedSignal = message.flushSignal;
            }
            else {
                message.flushSignal.setFuture(this.flushedSignal);
            }
            // terminalMessage always contains a flush signal, but flush signals aren't necessarily from the terminalMessage. If
            // this is the terminalMessage, we need to clear other pending flush signals from the queue and notify all of them
            // after completing the terminal flush
            if (message == terminalMessage) {
                terminalMessageDequeued = true;
                SettableFuture<Void> terminalFlushedSignal = requireNonNull(this.flushedSignal, "flushedSignal must be set");
                queue.removeIf(queuedMessage -> {
                    if (queuedMessage.flushSignal != null) {
                        queuedMessage.flushSignal.setFuture(terminalFlushedSignal);
                        return true;
                    }
                    return false;
                });
            }
            return null;
        }

        return message;
    }

    private LogRecord createDropSummaryRecord(Multiset<String> droppedSnapshot)
    {
        try {
            LogRecord record = new LogRecord(Level.SEVERE, dropSummaryFormatter.formatDropSummary(droppedSnapshot));
            record.setLoggerName(BufferedHandler.class.getName());
            return record;
        }
        catch (Exception e) {
            // Wrap exception with the proper classification
            throw new LogFormatException(e);
        }
    }

    private static class LogFormatException
            extends RuntimeException
    {
        LogFormatException(Throwable cause)
        {
            super(cause);
        }
    }

    @Override
    public void publish(LogRecord record)
    {
        try {
            if (!isLoggable(record)) {
                return;
            }

            if (inputClosed.get()) {
                return;
            }

            // Generate the message on the publishing thread to ensure we get the correct thread name.
            MessageAndSource message = toMessageAndSource(record);

            // Messages may be inserted after being closed, but they won't be processed if they come after the terminal message
            queueInsert(message);
        }
        catch (LogFormatException e) {
            reportError(null, e, FORMAT_FAILURE);
        }
        catch (Exception e) {
            reportError(null, e, GENERIC_FAILURE);
        }
    }

    private MessageAndSource toMessageAndSource(LogRecord record)
    {
        return new MessageAndSource(formatMessageBytes(record), determineSourceName(record), null);
    }

    private byte[] formatMessageBytes(LogRecord logRecord)
    {
        try {
            return getFormatter().format(logRecord).getBytes(UTF_8);
        }
        catch (Exception e) {
            // Wrap exception with the proper classification
            throw new LogFormatException(e);
        }
    }

    private static String determineSourceName(LogRecord record)
    {
        return requireNonNullElse(record.getLoggerName(), "UNKNOWN");
    }

    private void queueInsert(MessageAndSource message)
    {
        queueDrainLock.lock();
        try {
            queueInsertLocked(message);
        }
        finally {
            queueDrainLock.unlock();
        }
    }

    @GuardedBy("queueDrainLock")
    private void queueInsertLocked(MessageAndSource message)
    {
        if (terminalMessageDequeued) {
            return;
        }
        if (queue.size() + batchEnd >= maxBufferSize) {
            while (true) {
                int head = batchHead.get();
                int batchRemaining = Math.max(0, batchEnd - head);
                if (queue.size() + batchRemaining < maxBufferSize) {
                    break;
                }
                if (batchRemaining > 0) {
                    if (batchHead.compareAndSet(head, head + 1)) {
                        recordDropLocked(batch[head].sourceName());
                        batch[head] = null;
                    }
                    continue;
                }
                MessageAndSource toDrop = queuePollFirst();
                if (toDrop == null) {
                    if (terminalMessageDequeued) {
                        return; // Queue already terminated
                    }
                    continue;
                }
                recordDropLocked(toDrop.sourceName());
            }
        }
        queue.addLast(message);
        if (drainerWaiting) {
            drainerWaiting = false;
            LockSupport.unpark(drainerThread);
        }
    }

    @Override
    public void flush()
    {
        if (inputClosed.get()) {
            return;
        }

        // This technically does not follow traditional buffer flush semantics, but it is not needed for airlift logging uses
        flushMessageOutputSafe();
    }

    /**
     * Requests a full flush of all currently queued messages from the background thread. If the handler has already been closed,
     * The returned {@link ListenableFuture} will already be completed as no more background log processing can occur. Otherwise,
     * the returned future will complete when the background flush has completed.
     */
    public ListenableFuture<Void> requestFullFlush()
    {
        if (inputClosed.get()) {
            return nonCancellationPropagating(requireNonNull(terminalMessage.flushSignal(), "terminalMessage flush signal must not be null"));
        }

        SettableFuture<Void> flushedSignal = SettableFuture.create();
        queueDrainLock.lock();
        try {
            if (inputClosed.get() || terminalMessageDequeued) {
                flushedSignal = requireNonNull(terminalMessage.flushSignal(), "terminalMessage flush signal must not be null");
            }
            else {
                queueInsertLocked(new MessageAndSource(EMPTY_BYTES, "", flushedSignal));
            }
        }
        finally {
            queueDrainLock.unlock();
        }
        // Prevent caller cancellation of this future from interfering with other flush signals
        // that may be linked together via setFuture
        return nonCancellationPropagating(flushedSignal);
    }

    @Override
    public void close()
    {
        if (!inputClosed.compareAndSet(false, true)) {
            return;
        }
        queueInsert(terminalMessage);

        try {
            bufferDrainExecutor.shutdown();
            if (!bufferDrainExecutor.awaitTermination(maxCloseTime.toMillis(), TimeUnit.MILLISECONDS)) {
                reportError("Timed out waiting for data flush during close", null, CLOSE_FAILURE);
            }
        }
        catch (InterruptedException e) {
            reportError("Interrupted awaiting data flush during close", e, CLOSE_FAILURE);
            Thread.currentThread().interrupt();
        }
        finally {
            closeMessageOutputSafe();
        }
    }

    @VisibleForTesting
    boolean isDrainerWaiting()
    {
        queueDrainLock.lock();
        try {
            return drainerWaiting;
        }
        finally {
            queueDrainLock.unlock();
        }
    }

    @VisibleForTesting
    boolean isTerminalMessageDequeued()
    {
        queueDrainLock.lock();
        try {
            return terminalMessageDequeued;
        }
        finally {
            queueDrainLock.unlock();
        }
    }

    @VisibleForTesting
    MessageOutput getMessageOutput()
    {
        return messageOutput;
    }

    @Managed
    public long getDroppedMessages()
    {
        return droppedMessages.get();
    }

    private boolean writeMessageOutputSafe(byte[] message)
    {
        try {
            messageOutput.writeMessage(message);
            return true;
        }
        catch (Exception e) {
            reportError("Could not write to the MessageOutput", e, WRITE_FAILURE);
            return false;
        }
    }

    private void flushMessageOutputSafe()
    {
        try {
            messageOutput.flush();
        }
        catch (Exception e) {
            reportError("Could not flush the MessageOutput", e, FLUSH_FAILURE);
        }
    }

    private void closeMessageOutputSafe()
    {
        try {
            messageOutput.close();
        }
        catch (Exception e) {
            reportError("Could not close the MessageOutput", e, CLOSE_FAILURE);
        }
    }

    private record MessageAndSource(
            byte[] logMessage,
            String sourceName,
            // Only present on a control message that indicates a flush should occur. The logMessage will be discarded if this field is set
            @Nullable SettableFuture<Void> flushSignal)
    {
        private MessageAndSource
        {
            requireNonNull(logMessage, "logMessage is null");
            requireNonNull(sourceName, "sourceName is null");
        }
    }
}
