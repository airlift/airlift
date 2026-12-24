package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;

import java.util.Locale;

public record ForwardedHeaders(String scheme, boolean secure, String host, String remoteAddr)
{
    public static ForwardedHeaders resolve(HttpHeaders headers, boolean connectionSecure, ProcessForwardedMode mode)
    {
        return resolve(headers, connectionSecure, mode, null, null);
    }

    public static ForwardedHeaders resolve(
            HttpHeaders headers,
            boolean connectionSecure,
            ProcessForwardedMode mode,
            String targetScheme,
            String targetAuthority)
    {
        boolean hasTargetAuthority = targetAuthority != null && !targetAuthority.isBlank();
        String scheme = (hasTargetAuthority && targetScheme != null && !targetScheme.isBlank())
                ? targetScheme.toLowerCase(Locale.ROOT)
                : (connectionSecure ? "https" : "http");
        String host = hasTargetAuthority ? targetAuthority : headers.get(HttpHeaderNames.HOST);
        String remoteAddr = null;

        if (mode == ProcessForwardedMode.ACCEPT) {
            String rfcForwarded = headers.get("Forwarded");
            String rfcProto = null;
            String rfcHost = null;
            String rfcFor = null;
            if (rfcForwarded != null && !rfcForwarded.isBlank()) {
                String firstElement = firstElementOutsideQuotes(rfcForwarded);
                int pos = 0;
                int len = firstElement.length();
                while (pos < len) {
                    int semi = indexOfOutsideQuotes(firstElement, ';', pos);
                    String pair = (semi < 0 ? firstElement.substring(pos) : firstElement.substring(pos, semi)).trim();
                    pos = semi < 0 ? len : semi + 1;
                    int eq = pair.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String key = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                    String value = unquote(pair.substring(eq + 1).trim());
                    if (value.isEmpty()) {
                        continue;
                    }
                    switch (key) {
                        case "proto" -> {
                            if (rfcProto == null) {
                                rfcProto = value.toLowerCase(Locale.ROOT);
                            }
                        }
                        case "host" -> {
                            if (rfcHost == null) {
                                rfcHost = value;
                            }
                        }
                        case "for" -> {
                            if (rfcFor == null) {
                                rfcFor = normalizeForAddress(value);
                            }
                        }
                        default -> {
                        }
                    }
                }
            }

            if (rfcProto != null) {
                scheme = rfcProto;
            }
            else {
                String fwdProto = firstForwardedValue(headers.get("X-Forwarded-Proto"));
                if (fwdProto != null) {
                    scheme = fwdProto.toLowerCase(Locale.ROOT);
                }
            }

            if (rfcHost != null) {
                host = rfcHost;
            }
            else {
                String fwdHost = firstForwardedValue(headers.get("X-Forwarded-Host"));
                if (fwdHost != null) {
                    host = fwdHost;
                }
                String fwdPort = firstForwardedValue(headers.get("X-Forwarded-Port"));
                if (fwdPort != null && host != null && (fwdHost == null || !hasPort(fwdHost))) {
                    host = stripPort(host) + ":" + fwdPort;
                }
            }

            if (rfcFor != null) {
                remoteAddr = rfcFor;
            }
            else {
                String fwdFor = firstForwardedValue(headers.get("X-Forwarded-For"));
                if (fwdFor != null) {
                    remoteAddr = normalizeForAddress(fwdFor);
                }
            }
        }

        if (host != null) {
            host = stripDefaultPort(scheme, host);
        }

        return new ForwardedHeaders(scheme, "https".equalsIgnoreCase(scheme), host, remoteAddr);
    }

    private static boolean hasPort(String host)
    {
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            return close >= 0 && close + 1 < host.length() && host.charAt(close + 1) == ':';
        }
        return host.indexOf(':') >= 0;
    }

    private static String stripPort(String host)
    {
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            return close >= 0 ? host.substring(0, close + 1) : host;
        }
        int colon = host.indexOf(':');
        return colon >= 0 ? host.substring(0, colon) : host;
    }

    private static String stripDefaultPort(String scheme, String host)
    {
        String defaultSuffix;
        if ("http".equalsIgnoreCase(scheme)) {
            defaultSuffix = ":80";
        }
        else if ("https".equalsIgnoreCase(scheme)) {
            defaultSuffix = ":443";
        }
        else {
            return host;
        }
        if (hasPort(host) && host.endsWith(defaultSuffix)) {
            return host.substring(0, host.length() - defaultSuffix.length());
        }
        return host;
    }

    private static String normalizeForAddress(String value)
    {
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("_") || "unknown".equalsIgnoreCase(trimmed)) {
            return null;
        }
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close > 1) {
                return trimmed.substring(1, close);
            }
            return trimmed;
        }
        int firstColon = trimmed.indexOf(':');
        int lastColon = trimmed.lastIndexOf(':');
        // IPv4:port has a single colon; bare IPv6 has multiple colons
        if (firstColon > 0 && firstColon == lastColon) {
            return trimmed.substring(0, firstColon);
        }
        return trimmed;
    }

    private static String firstForwardedValue(String header)
    {
        if (header == null || header.isBlank()) {
            return null;
        }
        int comma = header.indexOf(',');
        String first = (comma >= 0 ? header.substring(0, comma) : header).trim();
        return first.isEmpty() ? null : first;
    }

    private static String firstElementOutsideQuotes(String value)
    {
        int comma = indexOfOutsideQuotes(value, ',', 0);
        return comma < 0 ? value : value.substring(0, comma);
    }

    private static int indexOfOutsideQuotes(String s, char target, int start)
    {
        boolean inQuotes = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && inQuotes && i + 1 < s.length()) {
                i++;
                continue;
            }
            if (c == '"') {
                inQuotes = !inQuotes;
            }
            else if (c == target && !inQuotes) {
                return i;
            }
        }
        return -1;
    }

    private static String unquote(String s)
    {
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            StringBuilder sb = new StringBuilder(s.length() - 2);
            for (int i = 1; i < s.length() - 1; i++) {
                char c = s.charAt(i);
                if (c == '\\' && i + 1 < s.length() - 1) {
                    sb.append(s.charAt(++i));
                }
                else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        return s;
    }
}
