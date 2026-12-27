package io.airlift.http.client.netty;

import com.aayushatharva.brotli4j.decoder.DecoderJNI;
import com.github.luben.zstd.ZstdBufferDecompressingStreamNoFinalizer;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.Brotli;
import io.netty.handler.codec.compression.JdkZlibDecoder;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.codec.compression.Zstd;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Streaming response body decompressor supporting gzip, deflate, brotli (br), and zstd.
 */
interface NettyResponseDecompressor
        extends Closeable
{
    @FunctionalInterface
    interface ChunkSink
    {
        void accept(ByteBuffer buffer)
                throws Exception;
    }

    void decode(ByteBuf input, ChunkSink sink)
            throws Exception;

    void finish(ChunkSink sink)
            throws Exception;

    @Override
    void close();

    static String buildAcceptEncodingHeader(boolean gzip, boolean brotli, boolean zstd)
    {
        StringBuilder sb = new StringBuilder();
        if (gzip) {
            sb.append("gzip");
        }
        if (brotli && Brotli.isAvailable()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append("br");
        }
        if (zstd && Zstd.isAvailable()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append("zstd");
        }
        return sb.toString();
    }

    static NettyResponseDecompressor create(
            String contentEncoding,
            boolean gzipEnabled,
            boolean brotliEnabled,
            boolean zstdEnabled)
            throws IOException
    {
        if (contentEncoding == null || contentEncoding.isBlank()) {
            return null;
        }
        String enc = contentEncoding.trim().toLowerCase(Locale.ROOT);
        return switch (enc) {
            case "gzip", "x-gzip" -> gzipEnabled ? new ZlibDecompressor(ZlibWrapper.GZIP) : null;
            case "deflate" -> gzipEnabled ? new ZlibDecompressor(ZlibWrapper.ZLIB_OR_NONE) : null;
            case "br" -> (brotliEnabled && Brotli.isAvailable()) ? new BrotliDecompressor() : null;
            case "zstd" -> (zstdEnabled && Zstd.isAvailable()) ? new ZstdDecompressor() : null;
            default -> null;
        };
    }

    final class ZlibDecompressor
            implements NettyResponseDecompressor
    {
        private final JdkZlibDecoder decoder;
        private final EmbeddedChannel channel;
        private boolean sawInput;

        ZlibDecompressor(ZlibWrapper wrapper)
        {
            this.decoder = new JdkZlibDecoder(wrapper, 0);
            this.channel = new EmbeddedChannel(decoder);
        }

        @Override
        public void decode(ByteBuf input, ChunkSink sink)
                throws Exception
        {
            if (!input.isReadable()) {
                return;
            }
            sawInput = true;
            channel.writeInbound(input.retainedSlice());
            drain(sink);
        }

        @Override
        public void finish(ChunkSink sink)
                throws Exception
        {
            channel.finish();
            drain(sink);
            if (sawInput && !decoder.isClosed()) {
                throw new IOException("Truncated compressed response stream");
            }
        }

        private void drain(ChunkSink sink)
                throws Exception
        {
            ByteBuf out;
            while ((out = channel.readInbound()) != null) {
                try {
                    if (out.isReadable()) {
                        sink.accept(out.nioBuffer());
                    }
                }
                finally {
                    out.release();
                }
            }
        }

        @Override
        public void close()
        {
            channel.finishAndReleaseAll();
        }
    }

    final class BrotliDecompressor
            implements NettyResponseDecompressor
    {
        private static final int INPUT_BUFFER_SIZE = 16 * 1024;
        private final DecoderJNI.Wrapper decoder;
        private boolean sawInput;
        private boolean closed;

        BrotliDecompressor()
                throws IOException
        {
            this.decoder = new DecoderJNI.Wrapper(INPUT_BUFFER_SIZE);
        }

        @Override
        public void decode(ByteBuf input, ChunkSink sink)
                throws Exception
        {
            if (!input.isReadable()) {
                return;
            }
            sawInput = true;
            int remaining = input.readableBytes();
            int idx = input.readerIndex();
            while (remaining > 0) {
                DecoderJNI.Status status = decoder.getStatus();
                if (status == DecoderJNI.Status.DONE) {
                    return;
                }
                if (status == DecoderJNI.Status.ERROR) {
                    throw new IOException("Corrupt brotli stream");
                }
                if (status == DecoderJNI.Status.NEEDS_MORE_OUTPUT) {
                    ByteBuffer out = decoder.pull();
                    if (out != null && out.hasRemaining()) {
                        sink.accept(out);
                    }
                    continue;
                }
                ByteBuffer inBuf = decoder.getInputBuffer();
                inBuf.clear();
                int copy = Math.min(remaining, inBuf.capacity());
                input.getBytes(idx, inBuf.slice(0, copy));
                idx += copy;
                remaining -= copy;
                decoder.push(copy);
                drainOutput(sink);
            }
        }

        @Override
        public void finish(ChunkSink sink)
                throws Exception
        {
            if (closed) {
                return;
            }
            drainOutput(sink);
            if (decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_INPUT) {
                decoder.push(0);
                drainOutput(sink);
            }
            if (sawInput && decoder.getStatus() != DecoderJNI.Status.DONE) {
                throw new IOException("Truncated or corrupt brotli stream");
            }
        }

        private void drainOutput(ChunkSink sink)
                throws Exception
        {
            while (true) {
                switch (decoder.getStatus()) {
                    case NEEDS_MORE_OUTPUT -> {
                        ByteBuffer out = decoder.pull();
                        if (out != null && out.hasRemaining()) {
                            sink.accept(out);
                        }
                    }
                    case ERROR -> throw new IOException("Corrupt brotli stream");
                    default -> {
                        return;
                    }
                }
            }
        }

        @Override
        public void close()
        {
            if (!closed) {
                closed = true;
                decoder.destroy();
            }
        }
    }

    final class ZstdDecompressor
            implements NettyResponseDecompressor
    {
        private static final int INITIAL_INPUT_BUFFER_SIZE = 16 * 1024;
        private static final int OUTPUT_BUFFER_SIZE = 32 * 1024;
        private static final ByteBuffer EMPTY_HEAP = ByteBuffer.allocate(0);

        private final ByteBuffer outputBuffer = ByteBuffer.allocate(OUTPUT_BUFFER_SIZE);
        private byte[] inputBuf = new byte[INITIAL_INPUT_BUFFER_SIZE];
        private ReusableZstdStream stream = new ReusableZstdStream();
        private boolean sawInput;
        private boolean closed;

        @Override
        public void decode(ByteBuf input, ChunkSink sink)
                throws Exception
        {
            if (!input.isReadable() || closed) {
                return;
            }
            sawInput = true;
            if (!stream.hasRemaining()) {
                stream.close();
                stream = new ReusableZstdStream();
            }

            ByteBuffer current = stream.currentSource();
            int leftover = current != null ? current.remaining() : 0;
            int readable = input.readableBytes();
            int needed = leftover + readable;
            if (needed > inputBuf.length) {
                int newSize = Math.max(inputBuf.length * 2, needed);
                byte[] grown = new byte[newSize];
                if (leftover > 0) {
                    current.get(grown, 0, leftover);
                }
                inputBuf = grown;
            }
            else if (leftover > 0) {
                System.arraycopy(current.array(), current.arrayOffset() + current.position(), inputBuf, 0, leftover);
            }
            input.getBytes(input.readerIndex(), inputBuf, leftover, readable);
            stream.setSource(ByteBuffer.wrap(inputBuf, 0, needed));
            drain(sink);
        }

        @Override
        public void finish(ChunkSink sink)
                throws Exception
        {
            if (closed) {
                return;
            }
            drain(sink);
            if (sawInput && stream.hasRemaining()) {
                throw new IOException("Truncated zstd response stream");
            }
        }

        private void drain(ChunkSink sink)
                throws Exception
        {
            while (stream.hasRemaining()) {
                outputBuffer.clear();
                int beforeRemaining = stream.sourceRemaining();
                int read = stream.read(outputBuffer);
                if (read > 0) {
                    outputBuffer.flip();
                    sink.accept(outputBuffer);
                }
                else if (!stream.hasRemaining() || stream.sourceRemaining() == beforeRemaining) {
                    break;
                }
            }
        }

        @Override
        public void close()
        {
            if (!closed) {
                closed = true;
                stream.close();
            }
        }

        private static final class ReusableZstdStream
                extends ZstdBufferDecompressingStreamNoFinalizer
        {
            ReusableZstdStream()
            {
                super(EMPTY_HEAP);
            }

            void setSource(ByteBuffer buffer)
            {
                this.source = buffer;
            }

            ByteBuffer currentSource()
            {
                return this.source;
            }

            int sourceRemaining()
            {
                ByteBuffer current = this.source;
                return current != null ? current.remaining() : 0;
            }
        }
    }
}
