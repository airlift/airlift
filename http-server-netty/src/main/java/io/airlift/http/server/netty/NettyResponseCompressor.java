package io.airlift.http.server.netty;

import com.aayushatharva.brotli4j.encoder.BrotliOutputStream;
import com.aayushatharva.brotli4j.encoder.Encoder;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdOutputStream;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.handler.codec.compression.Brotli;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http2.Http2Headers;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

public final class NettyResponseCompressor
{
    private static final Logger log = Logger.get(NettyResponseCompressor.class);

    public static final int GZIP_MIN_SIZE = 32;
    public static final int BROTLI_MIN_SIZE = 48;
    public static final int ZSTD_MIN_SIZE = 48;

    private static final boolean BROTLI_AVAILABLE = Brotli.isAvailable();
    private static final boolean ZSTD_AVAILABLE = io.netty.handler.codec.compression.Zstd.isAvailable();

    private final boolean gzipEnabled;
    private final boolean brotliEnabled;
    private final boolean zstdEnabled;

    public NettyResponseCompressor(boolean gzipEnabled, boolean brotliEnabled, boolean zstdEnabled)
    {
        this.gzipEnabled = gzipEnabled;
        this.brotliEnabled = brotliEnabled && BROTLI_AVAILABLE;
        this.zstdEnabled = zstdEnabled && ZSTD_AVAILABLE;
    }

    public boolean isAnyEnabled()
    {
        return gzipEnabled || brotliEnabled || zstdEnabled;
    }

    public FullHttpResponse compressIfEligible(ByteBufAllocator allocator, String acceptEncoding, FullHttpResponse response)
    {
        if (!isAnyEnabled() || acceptEncoding == null || acceptEncoding.isEmpty()) {
            return response;
        }
        HttpHeaders headers = response.headers();
        if (headers.contains(HttpHeaderNames.CONTENT_ENCODING)) {
            return response;
        }
        if (hasNoTransformDirective(headers.get(HttpHeaderNames.CACHE_CONTROL))) {
            return response;
        }
        if (isAlreadyCompressedContentType(headers.get(HttpHeaderNames.CONTENT_TYPE))) {
            return response;
        }
        int readable = response.content().readableBytes();
        if (readable < GZIP_MIN_SIZE) {
            return response;
        }

        String encoding = selectEncoding(acceptEncoding, readable);
        if (encoding == null) {
            return response;
        }

        try {
            ByteBuf compressed = compress(allocator, encoding, response.content());
            if (compressed == null) {
                return response;
            }
            headers.set(HttpHeaderNames.CONTENT_ENCODING, encoding);
            addVaryAcceptEncoding(headers);
            weakenStrongEtag(headers);
            if (headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
                headers.setInt(HttpHeaderNames.CONTENT_LENGTH, compressed.readableBytes());
            }
            DefaultFullHttpResponse replaced = new DefaultFullHttpResponse(
                    response.protocolVersion(),
                    response.status(),
                    compressed,
                    headers,
                    response.trailingHeaders());
            response.release();
            return replaced;
        }
        catch (IOException e) {
            log.debug(e, "Failed to compress response with %s", encoding);
            return response;
        }
    }

    public ByteBuf compressIfEligible(ByteBufAllocator allocator, String acceptEncoding, Http2Headers headers, ByteBuf content)
    {
        if (!isAnyEnabled() || acceptEncoding == null || acceptEncoding.isEmpty()) {
            return content;
        }
        if (headers.contains(HttpHeaderNames.CONTENT_ENCODING)) {
            return content;
        }
        CharSequence cacheControl = headers.get(HttpHeaderNames.CACHE_CONTROL);
        if (cacheControl != null && hasNoTransformDirective(cacheControl.toString())) {
            return content;
        }
        CharSequence contentType = headers.get(HttpHeaderNames.CONTENT_TYPE);
        if (contentType != null && isAlreadyCompressedContentType(contentType.toString())) {
            return content;
        }
        int readable = content.readableBytes();
        if (readable < GZIP_MIN_SIZE) {
            return content;
        }

        String encoding = selectEncoding(acceptEncoding, readable);
        if (encoding == null) {
            return content;
        }

        try {
            ByteBuf compressed = compress(allocator, encoding, content);
            if (compressed == null) {
                return content;
            }
            headers.set(HttpHeaderNames.CONTENT_ENCODING, encoding);
            addVaryAcceptEncoding(headers);
            weakenStrongEtag(headers);
            if (headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
                headers.setInt(HttpHeaderNames.CONTENT_LENGTH, compressed.readableBytes());
            }
            if (content.refCnt() > 0) {
                content.release();
            }
            return compressed;
        }
        catch (IOException e) {
            log.debug(e, "Failed to compress response with %s", encoding);
            return content;
        }
    }

    public String selectStreamingEncoding(String acceptEncoding, HttpHeaders headers)
    {
        if (!isAnyEnabled() || acceptEncoding == null || acceptEncoding.isEmpty()) {
            return null;
        }
        if (headers.contains(HttpHeaderNames.CONTENT_ENCODING)) {
            return null;
        }
        if (hasNoTransformDirective(headers.get(HttpHeaderNames.CACHE_CONTROL))) {
            return null;
        }
        if (isAlreadyCompressedContentType(headers.get(HttpHeaderNames.CONTENT_TYPE))) {
            return null;
        }
        return selectEncoding(acceptEncoding, Integer.MAX_VALUE);
    }

    public OutputStream wrapStream(String encoding, OutputStream sink)
            throws IOException
    {
        return switch (encoding) {
            case "gzip" -> new GZIPOutputStream(sink, 4096, true);
            case "br" -> new BrotliOutputStream(sink, new Encoder.Parameters().setQuality(4));
            case "zstd" -> new ZstdOutputStream(sink);
            default -> throw new IllegalArgumentException("Unsupported encoding: " + encoding);
        };
    }

    public void prepareCompressedHeaders(HttpHeaders headers, String encoding)
    {
        headers.set(HttpHeaderNames.CONTENT_ENCODING, encoding);
        headers.remove(HttpHeaderNames.CONTENT_LENGTH);
        addVaryAcceptEncoding(headers);
        weakenStrongEtag(headers);
    }

    private String selectEncoding(String acceptEncoding, int contentLength)
    {
        double zstdQ = -1.0;
        double brQ = -1.0;
        double gzipQ = -1.0;
        double wildcardQ = -1.0;

        for (String part : acceptEncoding.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String token = trimmed;
            double q = 1.0;
            int semi = trimmed.indexOf(';');
            if (semi >= 0) {
                token = trimmed.substring(0, semi).trim();
                for (String param : trimmed.substring(semi + 1).split(";")) {
                    int eq = param.indexOf('=');
                    if (eq > 0 && "q".equalsIgnoreCase(param.substring(0, eq).trim())) {
                        try {
                            q = Double.parseDouble(param.substring(eq + 1).trim());
                        }
                        catch (NumberFormatException ignored) {
                            q = 0.0;
                        }
                    }
                }
            }
            String normalized = token.toLowerCase(Locale.ROOT);
            switch (normalized) {
                case "zstd" -> zstdQ = Math.max(zstdQ, q);
                case "br" -> brQ = Math.max(brQ, q);
                case "gzip" -> gzipQ = Math.max(gzipQ, q);
                case "*" -> wildcardQ = Math.max(wildcardQ, q);
                default -> {
                }
            }
        }

        // RFC 9110 §12.5.3: '*' applies only to codings not explicitly listed
        double effectiveZstd = (zstdEnabled && contentLength >= ZSTD_MIN_SIZE)
                ? (zstdQ >= 0.0 ? zstdQ : wildcardQ)
                : 0.0;
        double effectiveBr = (brotliEnabled && contentLength >= BROTLI_MIN_SIZE)
                ? (brQ >= 0.0 ? brQ : wildcardQ)
                : 0.0;
        double effectiveGzip = (gzipEnabled && contentLength >= GZIP_MIN_SIZE)
                ? (gzipQ >= 0.0 ? gzipQ : wildcardQ)
                : 0.0;

        String bestEncoding = null;
        double bestQ = 0.0;
        if (effectiveZstd > bestQ) {
            bestQ = effectiveZstd;
            bestEncoding = "zstd";
        }
        if (effectiveBr > bestQ) {
            bestQ = effectiveBr;
            bestEncoding = "br";
        }
        if (effectiveGzip > bestQ) {
            bestEncoding = "gzip";
        }
        return bestEncoding;
    }

    private static void weakenStrongEtag(HttpHeaders headers)
    {
        String etag = headers.get(HttpHeaderNames.ETAG);
        if (etag != null && etag.startsWith("\"") && etag.endsWith("\"") && etag.length() >= 2) {
            headers.set(HttpHeaderNames.ETAG, "W/" + etag);
        }
    }

    private static void weakenStrongEtag(Http2Headers headers)
    {
        CharSequence raw = headers.get(HttpHeaderNames.ETAG);
        if (raw != null) {
            String etag = raw.toString();
            if (etag.startsWith("\"") && etag.endsWith("\"") && etag.length() >= 2) {
                headers.set(HttpHeaderNames.ETAG, "W/" + etag);
            }
        }
    }

    private static boolean hasNoTransformDirective(String cacheControl)
    {
        if (cacheControl == null || cacheControl.isEmpty()) {
            return false;
        }
        for (String directive : cacheControl.split(",")) {
            if ("no-transform".equalsIgnoreCase(directive.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAlreadyCompressedContentType(String contentType)
    {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        int semi = contentType.indexOf(';');
        String mediaType = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim().toLowerCase(Locale.ROOT);
        if (mediaType.startsWith("video/") || mediaType.startsWith("audio/")) {
            return true;
        }
        if (mediaType.startsWith("image/") && !"image/svg+xml".equals(mediaType)) {
            return true;
        }
        return switch (mediaType) {
            case "application/gzip",
                 "application/x-gzip",
                 "application/zip",
                 "application/zstd",
                 "application/x-brotli",
                 "application/pdf",
                 "text/event-stream" -> true;
            default -> false;
        };
    }

    private static void addVaryAcceptEncoding(HttpHeaders headers)
    {
        String existing = headers.get(HttpHeaderNames.VARY);
        if (existing == null || existing.isBlank()) {
            headers.set(HttpHeaderNames.VARY, "Accept-Encoding");
            return;
        }
        for (String token : existing.split(",")) {
            String trimmed = token.trim();
            if ("*".equals(trimmed) || "Accept-Encoding".equalsIgnoreCase(trimmed)) {
                return;
            }
        }
        headers.set(HttpHeaderNames.VARY, existing + ", Accept-Encoding");
    }

    private static void addVaryAcceptEncoding(Http2Headers headers)
    {
        CharSequence raw = headers.get(HttpHeaderNames.VARY);
        if (raw == null) {
            headers.set(HttpHeaderNames.VARY, "Accept-Encoding");
            return;
        }
        String existing = raw.toString();
        if (existing.isBlank()) {
            headers.set(HttpHeaderNames.VARY, "Accept-Encoding");
            return;
        }
        for (String token : existing.split(",")) {
            String trimmed = token.trim();
            if ("*".equals(trimmed) || "Accept-Encoding".equalsIgnoreCase(trimmed)) {
                return;
            }
        }
        headers.set(HttpHeaderNames.VARY, existing + ", Accept-Encoding");
    }

    private static ByteBuf compress(ByteBufAllocator allocator, String encoding, ByteBuf source)
            throws IOException
    {
        int readable = source.readableBytes();
        return switch (encoding) {
            case "gzip" -> {
                ByteBuf out = allocator.buffer(Math.max(64, readable / 2));
                boolean success = false;
                try (GZIPOutputStream gzip = new GZIPOutputStream(new ByteBufOutputStream(out))) {
                    if (source.hasArray()) {
                        gzip.write(source.array(), source.arrayOffset() + source.readerIndex(), readable);
                    }
                    else if (source.nioBufferCount() == 1) {
                        ByteBuffer nio = source.nioBuffer();
                        byte[] scratch = new byte[Math.min(readable, 8192)];
                        while (nio.hasRemaining()) {
                            int chunk = Math.min(nio.remaining(), scratch.length);
                            nio.get(scratch, 0, chunk);
                            gzip.write(scratch, 0, chunk);
                        }
                    }
                    else {
                        byte[] scratch = new byte[Math.min(readable, 8192)];
                        int offset = source.readerIndex();
                        int remaining = readable;
                        while (remaining > 0) {
                            int chunk = Math.min(remaining, scratch.length);
                            source.getBytes(offset, scratch, 0, chunk);
                            gzip.write(scratch, 0, chunk);
                            offset += chunk;
                            remaining -= chunk;
                        }
                    }
                    gzip.finish();
                    success = true;
                    yield out;
                }
                finally {
                    if (!success) {
                        out.release();
                    }
                }
            }
            case "br" -> {
                byte[] raw = new byte[readable];
                source.getBytes(source.readerIndex(), raw);
                byte[] encoded = Encoder.compress(raw, new Encoder.Parameters().setQuality(4));
                ByteBuf out = allocator.buffer(encoded.length);
                out.writeBytes(encoded);
                yield out;
            }
            case "zstd" -> {
                int maxBound = (int) Zstd.compressBound(readable);
                if (source.isDirect() && source.nioBufferCount() == 1) {
                    ByteBuf out = allocator.directBuffer(maxBound);
                    boolean success = false;
                    try {
                        ByteBuffer dst = out.nioBuffer(0, maxBound);
                        long written = Zstd.compress(dst, source.nioBuffer(), 3);
                        if (Zstd.isError(written)) {
                            throw new IOException("Zstd compression failed: " + Zstd.getErrorName(written));
                        }
                        out.writerIndex((int) written);
                        success = true;
                        yield out;
                    }
                    finally {
                        if (!success) {
                            out.release();
                        }
                    }
                }
                byte[] raw = new byte[readable];
                source.getBytes(source.readerIndex(), raw);
                byte[] encoded = Zstd.compress(raw);
                ByteBuf out = allocator.buffer(encoded.length);
                out.writeBytes(encoded);
                yield out;
            }
            default -> null;
        };
    }
}
