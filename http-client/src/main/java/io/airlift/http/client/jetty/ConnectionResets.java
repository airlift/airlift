package io.airlift.http.client.jetty;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Request;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

import static java.util.Objects.requireNonNull;

/**
 * Coordinates the connection resets of a client per origin.
 * <p>
 * A request is {@link #stamp stamped} with the reset state of its origin when it is sent on a connection.
 * When the request fails, {@link #reset} runs the reset of the connections to the origin, unless the request
 * was not sent on a connection, was sent while a reset was running, or a reset of its origin ran since it
 * was sent: such a request may have failed because of that reset, and the connections opened since then are
 * not related to its failure.
 * <p>
 * States are kept in a bounded cache of up to 10,000 origins. If an origin is evicted while its reset is
 * running, a concurrent failure for that origin may trigger one additional reset; because all stamps come
 * from a single monotonic counter, stale failures cannot cause repeated resets once the cache settles.
 */
final class ConnectionResets
{
    // The state of an origin is the stamp of its last reset, or a negative stamp while a reset is running.
    // All stamps come from one counter, so a stamp is never repeated, not even after an idle origin was forgotten.
    private static final String STAMP = ConnectionResets.class.getName() + ".stamp";

    private final AtomicLong stamps = new AtomicLong();
    private final Cache<String, AtomicLong> states = CacheBuilder.newBuilder().maximumSize(10_000).build();

    // Records in a request that is sent on a connection the reset state of its origin at that moment
    void stamp(Request request)
    {
        try {
            AtomicLong state = states.asMap().computeIfAbsent(origin(request), _ -> new AtomicLong(stamps.get()));
            request.attribute(STAMP, state.get());
        }
        catch (RuntimeException ignored) {
            // a request with an origin that cannot be determined is never reset
        }
    }

    /**
     * Runs the reset of the connections to the origin of a request that failed on a connection.
     *
     * @return what the reset returned, or -1 when the request was not sent on a connection, was sent while
     *         a reset was running, or a reset of its origin ran since the request was sent
     */
    int reset(Request failedRequest, IntSupplier reset)
    {
        if (!(failedRequest.getAttributes().get(STAMP) instanceof Long sentAfter) || sentAfter < 0) {
            return -1;
        }
        AtomicLong state = states.asMap().computeIfAbsent(origin(failedRequest), _ -> new AtomicLong(stamps.get()));
        if (!state.compareAndSet(sentAfter, -stamps.incrementAndGet())) {
            return -1;
        }
        try {
            return reset.getAsInt();
        }
        finally {
            state.set(stamps.incrementAndGet());
        }
    }

    // The origin is the scheme, the host and the effective port
    private static String origin(Request request)
    {
        String scheme = requireNonNull(request.getScheme(), "scheme is null").toLowerCase(Locale.ENGLISH);
        return scheme + "://" + requireNonNull(request.getHost(), "host is null").toLowerCase(Locale.ENGLISH) + ":" + HttpClient.normalizePort(scheme, request.getPort());
    }
}
