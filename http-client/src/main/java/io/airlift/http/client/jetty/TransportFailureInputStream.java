package io.airlift.http.client.jetty;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

/**
 * Reports failures produced by the transport stream while preserving them for the caller.
 * Application response handlers and response-size wrappers sit outside this stream.
 * <p>
 * <b>Thread-safety:</b> the class is not thread-safe.
 */
class TransportFailureInputStream
        extends InputStream
{
    private final InputStream delegate;
    private final Consumer<Throwable> failureHandler;
    private boolean closed;

    public TransportFailureInputStream(InputStream delegate, Consumer<Throwable> failureHandler)
    {
        this.delegate = requireNonNull(delegate, "delegate is null");
        this.failureHandler = requireNonNull(failureHandler, "failureHandler is null");
    }

    @Override
    public int read()
            throws IOException
    {
        try {
            return delegate.read();
        }
        catch (IOException | RuntimeException e) {
            failed(e);
            throw e;
        }
    }

    @Override
    public int read(byte[] b, int off, int len)
            throws IOException
    {
        try {
            return delegate.read(b, off, len);
        }
        catch (IOException | RuntimeException e) {
            failed(e);
            throw e;
        }
    }

    @Override
    public long skip(long n)
            throws IOException
    {
        try {
            return delegate.skip(n);
        }
        catch (IOException | RuntimeException e) {
            failed(e);
            throw e;
        }
    }

    private void failed(Throwable failure)
    {
        if (!closed) {
            failureHandler.accept(failure);
        }
    }

    @Override
    public void close()
            throws IOException
    {
        closed = true;
        delegate.close();
    }
}
