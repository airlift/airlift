package io.airlift.jaxrs.netty;

import java.nio.ByteBuffer;
import java.util.List;

import static java.util.Objects.requireNonNull;

/**
 * Zero-copy multi-buffer JAX-RS response entity.
 *
 * <p>When returned from a resource method (directly or inside a {@link jakarta.ws.rs.core.Response}),
 * Netty wraps the supplied {@link ByteBuffer} slices into a gather-written {@code CompositeByteBuf}
 * without copying bytes through an intermediate {@link java.io.OutputStream}.
 * Callers must ensure the backing memory of every buffer remains immutable until the HTTP response write completes.
 */
public record ByteBufferListEntity(List<ByteBuffer> buffers)
{
    public ByteBufferListEntity
    {
        buffers = List.copyOf(requireNonNull(buffers, "buffers is null"));
    }

    public int totalBytes()
    {
        int total = 0;
        for (ByteBuffer buffer : buffers) {
            total = Math.addExact(total, buffer.remaining());
        }
        return total;
    }
}
