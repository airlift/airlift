package io.airlift.http.server.netty;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.encoder.Encoder;
import com.github.luben.zstd.Zstd;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.ByteBufUtil;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;

import java.io.IOException;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

public final class NettyResponseCompressor
{
    private static final Logger log = Logger.get(NettyResponseCompressor.class);

    public static final int GZIP_MIN_SIZE = 32;
    public static final int BROTLI_MIN_SIZE = 48;
    public static final int ZSTD_MIN_SIZE = 48;

    private static final boolean BROTLI_AVAILABLE;
    private static final boolean ZSTD_AVAILABLE;

    static {
        boolean brotli = false;
        try {
            Brotli4jLoader.ensureAvailability();
            brotli = Brotli4jLoader.isAvailable();
        }
        catch (Throwable t) {
            log.debug(t, "Brotli native library unavailable");
        }
        BROTLI_AVAILABLE = brotli;

        boolean zstd = false;
        try {
            Zstd.compress(new byte[1]);
            zstd = true;
        }
        catch (Throwable t) {
            log.debug(t, "Zstd native library unavailable");
        }
        ZSTD_AVAILABLE = zstd;
    }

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

    private static ByteBuf compress(ByteBufAllocator allocator, String encoding, ByteBuf source)
            throws IOException
    {
        byte[] raw = ByteBufUtil.getBytes(source);
        return switch (encoding) {
            case "gzip" -> {
                ByteBuf out = allocator.buffer(Math.max(64, raw.length / 2));
                boolean success = false;
                try (GZIPOutputStream gzip = new GZIPOutputStream(new ByteBufOutputStream(out))) {
                    gzip.write(raw);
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
                byte[] encoded = Encoder.compress(raw, new Encoder.Parameters().setQuality(4));
                ByteBuf out = allocator.buffer(encoded.length);
                out.writeBytes(encoded);
                yield out;
            }
            case "zstd" -> {
                byte[] encoded = Zstd.compress(raw);
                ByteBuf out = allocator.buffer(encoded.length);
                out.writeBytes(encoded);
                yield out;
            }
            default -> null;
        };
    }
}
