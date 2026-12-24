package io.airlift.http.client.netty;

import com.google.common.collect.ListMultimap;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.StreamingResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.requireNonNull;

/**
 * Pull-based {@link StreamingResponse} fed by Netty I/O events with bounded queue backpressure.
 */
final class NettyStreamingResponse
        implements StreamingResponse
{
    private static final int MAX_BUFFERED_CHUNKS = 32;
    private static final Object EOF_SENTINEL = new Object();

    private final ResponseMetadata metadata;
    private final Runnable cancelAction;
    private final Runnable resumeReadAction;
    private final Runnable pauseReadAction;
    private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final AtomicBoolean readPaused = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong bytesRead = new AtomicLong();
    private final StreamingInputStream inputStream = new StreamingInputStream();

    NettyStreamingResponse(
            ResponseMetadata metadata,
            Runnable cancelAction,
            Runnable pauseReadAction,
            Runnable resumeReadAction)
    {
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.cancelAction = requireNonNull(cancelAction, "cancelAction is null");
        this.pauseReadAction = requireNonNull(pauseReadAction, "pauseReadAction is null");
        this.resumeReadAction = requireNonNull(resumeReadAction, "resumeReadAction is null");
    }

    void onData(ByteBuffer buffer)
    {
        if (closed.get() || !buffer.hasRemaining()) {
            return;
        }
        byte[] copy = new byte[buffer.remaining()];
        buffer.get(copy);
        queue.offer(copy);
        if (queue.size() >= MAX_BUFFERED_CHUNKS && readPaused.compareAndSet(false, true)) {
            pauseReadAction.run();
        }
    }

    void onComplete()
    {
        queue.offer(EOF_SENTINEL);
    }

    void onError(Throwable cause)
    {
        queue.offer(new ErrorSentinel(cause));
    }

    @Override
    public HttpVersion getHttpVersion()
    {
        return metadata.getHttpVersion();
    }

    @Override
    public int getStatusCode()
    {
        return metadata.getStatusCode();
    }

    @Override
    public ListMultimap<HeaderName, String> getHeaders()
    {
        return metadata.getHeaders();
    }

    @Override
    public Content getContent()
    {
        return new InputStreamContent(inputStream);
    }

    @Override
    public InputStream getInputStream()
    {
        return inputStream;
    }

    @Override
    public long getBytesRead()
    {
        return bytesRead.get();
    }

    @Override
    public void close()
    {
        if (closed.compareAndSet(false, true)) {
            queue.clear();
            queue.offer(EOF_SENTINEL);
            cancelAction.run();
        }
    }

    private record ErrorSentinel(Throwable cause) {}

    private final class StreamingInputStream
            extends InputStream
    {
        private byte[] current;
        private int offset;
        private boolean eof;

        @Override
        public int read()
                throws IOException
        {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return n < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len)
                throws IOException
        {
            if (len == 0) {
                return 0;
            }
            if (eof) {
                return -1;
            }
            if (!ensureCurrent()) {
                return -1;
            }
            int available = current.length - offset;
            int toCopy = Math.min(len, available);
            System.arraycopy(current, offset, b, off, toCopy);
            offset += toCopy;
            bytesRead.addAndGet(toCopy);
            if (offset >= current.length) {
                current = null;
                offset = 0;
            }
            return toCopy;
        }

        @Override
        public int available()
        {
            if (current != null) {
                return current.length - offset;
            }
            Object peek = queue.peek();
            if (peek instanceof byte[] bytes) {
                return bytes.length;
            }
            return 0;
        }

        @Override
        public void close()
        {
            NettyStreamingResponse.this.close();
        }

        private boolean ensureCurrent()
                throws IOException
        {
            while (current == null || offset >= current.length) {
                Object next;
                try {
                    next = queue.take();
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while reading response stream");
                }
                if (queue.size() <= MAX_BUFFERED_CHUNKS / 2 && readPaused.compareAndSet(true, false)) {
                    resumeReadAction.run();
                }
                if (next == EOF_SENTINEL) {
                    eof = true;
                    return false;
                }
                if (next instanceof ErrorSentinel err) {
                    eof = true;
                    Throwable cause = err.cause();
                    if (cause instanceof IOException ioe) {
                        throw ioe;
                    }
                    throw new IOException(cause.getMessage(), cause);
                }
                current = (byte[]) next;
                offset = 0;
            }
            return true;
        }
    }
}
