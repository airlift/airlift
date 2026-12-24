package io.airlift.http.server.netty;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;

import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Zero-copy {@link HttpHeaders} adapter over Netty's {@link Http2Headers}, eliminating
 * per-request {@code DefaultHttpHeaders} hash table allocation and header copying on HTTP/2 ingress.
 */
final class Http2HttpHeadersAdapter
        extends HttpHeaders
{
    private final Http2Headers h2;
    private boolean authoritySuppressed;

    Http2HttpHeadersAdapter(Http2Headers h2)
    {
        this.h2 = requireNonNull(h2, "h2 is null");
    }

    @Override
    public String get(String name)
    {
        return get((CharSequence) name);
    }

    @Override
    public String get(CharSequence name)
    {
        if (name == null || (name.length() > 0 && name.charAt(0) == ':')) {
            return null;
        }
        CharSequence lower = toLowerAscii(name);
        if (isCookie(lower)) {
            return getJoinedCookie();
        }
        CharSequence value = h2.get(lower);
        if (value == null && !authoritySuppressed && isHost(lower)) {
            value = h2.authority();
        }
        return value == null ? null : value.toString();
    }

    @Override
    public Integer getInt(CharSequence name)
    {
        String value = get(name);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public int getInt(CharSequence name, int defaultValue)
    {
        Integer value = getInt(name);
        return value != null ? value : defaultValue;
    }

    @Override
    public Short getShort(CharSequence name)
    {
        String value = get(name);
        if (value == null) {
            return null;
        }
        try {
            return Short.valueOf(value);
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public short getShort(CharSequence name, short defaultValue)
    {
        Short value = getShort(name);
        return value != null ? value : defaultValue;
    }

    @Override
    public Long getTimeMillis(CharSequence name)
    {
        if (name == null || (name.length() > 0 && name.charAt(0) == ':')) {
            return null;
        }
        return h2.getTimeMillis(toLowerAscii(name));
    }

    @Override
    public long getTimeMillis(CharSequence name, long defaultValue)
    {
        Long value = getTimeMillis(name);
        return value != null ? value : defaultValue;
    }

    @Override
    public List<String> getAll(String name)
    {
        return getAll((CharSequence) name);
    }

    @Override
    public List<String> getAll(CharSequence name)
    {
        if (name == null || (name.length() > 0 && name.charAt(0) == ':')) {
            return List.of();
        }
        CharSequence lower = toLowerAscii(name);
        if (isCookie(lower)) {
            String cookie = getJoinedCookie();
            return cookie == null ? List.of() : List.of(cookie);
        }
        List<CharSequence> raw = h2.getAll(lower);
        if (raw.isEmpty()) {
            if (!authoritySuppressed && isHost(lower)) {
                CharSequence authority = h2.authority();
                if (authority != null) {
                    return List.of(authority.toString());
                }
            }
            return List.of();
        }
        if (raw.size() == 1) {
            return List.of(raw.getFirst().toString());
        }
        List<String> result = new ArrayList<>(raw.size());
        for (CharSequence value : raw) {
            result.add(value.toString());
        }
        return result;
    }

    @Override
    public List<Map.Entry<String, String>> entries()
    {
        List<Map.Entry<String, String>> result = new ArrayList<>(h2.size());
        if (hasSyntheticHost()) {
            result.add(new SimpleImmutableEntry<>(HttpHeaderNames.HOST.toString(), h2.authority().toString()));
        }
        StringBuilder cookieBuilder = null;
        for (Map.Entry<CharSequence, CharSequence> entry : h2) {
            CharSequence key = entry.getKey();
            if (key.length() > 0 && key.charAt(0) == ':') {
                continue;
            }
            if (isCookie(key)) {
                if (cookieBuilder == null) {
                    cookieBuilder = new StringBuilder(entry.getValue());
                }
                else {
                    cookieBuilder.append("; ").append(entry.getValue());
                }
                continue;
            }
            result.add(new SimpleImmutableEntry<>(key.toString(), entry.getValue().toString()));
        }
        if (cookieBuilder != null) {
            result.add(new SimpleImmutableEntry<>(HttpHeaderNames.COOKIE.toString(), cookieBuilder.toString()));
        }
        return result;
    }

    @Override
    public boolean contains(String name)
    {
        return contains((CharSequence) name);
    }

    @Override
    public boolean contains(CharSequence name)
    {
        if (name == null || (name.length() > 0 && name.charAt(0) == ':')) {
            return false;
        }
        CharSequence lower = toLowerAscii(name);
        if (h2.contains(lower)) {
            return true;
        }
        return !authoritySuppressed && isHost(lower) && h2.authority() != null;
    }

    @Deprecated
    @Override
    public Iterator<Map.Entry<String, String>> iterator()
    {
        return entries().iterator();
    }

    @Override
    public Iterator<Map.Entry<CharSequence, CharSequence>> iteratorCharSequence()
    {
        List<Map.Entry<CharSequence, CharSequence>> result = new ArrayList<>(h2.size());
        if (hasSyntheticHost()) {
            result.add(new SimpleImmutableEntry<>(HttpHeaderNames.HOST, h2.authority()));
        }
        StringBuilder cookieBuilder = null;
        for (Map.Entry<CharSequence, CharSequence> entry : h2) {
            CharSequence key = entry.getKey();
            if (key.length() > 0 && key.charAt(0) == ':') {
                continue;
            }
            if (isCookie(key)) {
                if (cookieBuilder == null) {
                    cookieBuilder = new StringBuilder(entry.getValue());
                }
                else {
                    cookieBuilder.append("; ").append(entry.getValue());
                }
                continue;
            }
            result.add(entry);
        }
        if (cookieBuilder != null) {
            result.add(new SimpleImmutableEntry<>(HttpHeaderNames.COOKIE, cookieBuilder.toString()));
        }
        return result.iterator();
    }

    @Override
    public boolean isEmpty()
    {
        if (hasSyntheticHost()) {
            return false;
        }
        for (Map.Entry<CharSequence, CharSequence> entry : h2) {
            CharSequence key = entry.getKey();
            if (key.length() == 0 || key.charAt(0) != ':') {
                return false;
            }
        }
        return true;
    }

    @Override
    public int size()
    {
        int count = hasSyntheticHost() ? 1 : 0;
        boolean sawCookie = false;
        for (Map.Entry<CharSequence, CharSequence> entry : h2) {
            CharSequence key = entry.getKey();
            if (key.length() > 0 && key.charAt(0) == ':') {
                continue;
            }
            if (isCookie(key)) {
                if (!sawCookie) {
                    sawCookie = true;
                    count++;
                }
                continue;
            }
            count++;
        }
        return count;
    }

    @Override
    public Set<String> names()
    {
        Set<String> result = new LinkedHashSet<>();
        if (hasSyntheticHost()) {
            result.add(HttpHeaderNames.HOST.toString());
        }
        for (CharSequence name : h2.names()) {
            if (name.length() > 0 && name.charAt(0) == ':') {
                continue;
            }
            result.add(name.toString());
        }
        return result;
    }

    @Override
    public HttpHeaders add(String name, Object value)
    {
        return add((CharSequence) name, value);
    }

    @Override
    public HttpHeaders add(CharSequence name, Object value)
    {
        h2.add(toLowerAscii(name), value.toString());
        return this;
    }

    @Override
    public HttpHeaders add(String name, Iterable<?> values)
    {
        return add((CharSequence) name, values);
    }

    @Override
    public HttpHeaders add(CharSequence name, Iterable<?> values)
    {
        CharSequence lower = toLowerAscii(name);
        for (Object value : values) {
            h2.add(lower, value.toString());
        }
        return this;
    }

    @Override
    public HttpHeaders addInt(CharSequence name, int value)
    {
        h2.addInt(toLowerAscii(name), value);
        return this;
    }

    @Override
    public HttpHeaders addShort(CharSequence name, short value)
    {
        h2.addShort(toLowerAscii(name), value);
        return this;
    }

    @Override
    public HttpHeaders set(String name, Object value)
    {
        return set((CharSequence) name, value);
    }

    @Override
    public HttpHeaders set(CharSequence name, Object value)
    {
        CharSequence lower = toLowerAscii(name);
        if (isHost(lower)) {
            authoritySuppressed = true;
        }
        h2.set(lower, value.toString());
        return this;
    }

    @Override
    public HttpHeaders set(String name, Iterable<?> values)
    {
        return set((CharSequence) name, values);
    }

    @Override
    public HttpHeaders set(CharSequence name, Iterable<?> values)
    {
        CharSequence lower = toLowerAscii(name);
        if (isHost(lower)) {
            authoritySuppressed = true;
        }
        h2.remove(lower);
        for (Object value : values) {
            h2.add(lower, value.toString());
        }
        return this;
    }

    @Override
    public HttpHeaders setInt(CharSequence name, int value)
    {
        h2.setInt(toLowerAscii(name), value);
        return this;
    }

    @Override
    public HttpHeaders setShort(CharSequence name, short value)
    {
        h2.setShort(toLowerAscii(name), value);
        return this;
    }

    @Override
    public HttpHeaders remove(String name)
    {
        return remove((CharSequence) name);
    }

    @Override
    public HttpHeaders remove(CharSequence name)
    {
        if (name == null) {
            return this;
        }
        CharSequence lower = toLowerAscii(name);
        if (isHost(lower)) {
            authoritySuppressed = true;
        }
        h2.remove(lower);
        return this;
    }

    @Override
    public HttpHeaders clear()
    {
        authoritySuppressed = true;
        h2.clear();
        return this;
    }

    private boolean hasSyntheticHost()
    {
        return !authoritySuppressed && !h2.contains(HttpHeaderNames.HOST) && h2.authority() != null;
    }

    private String getJoinedCookie()
    {
        List<CharSequence> cookies = h2.getAll(HttpHeaderNames.COOKIE);
        if (cookies.isEmpty()) {
            return null;
        }
        if (cookies.size() == 1) {
            return cookies.getFirst().toString();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cookies.size(); i++) {
            if (i > 0) {
                sb.append("; ");
            }
            sb.append(cookies.get(i));
        }
        return sb.toString();
    }

    private static boolean isHost(CharSequence lower)
    {
        return AsciiString.contentEquals(lower, HttpHeaderNames.HOST);
    }

    private static boolean isCookie(CharSequence lower)
    {
        return AsciiString.contentEquals(lower, HttpHeaderNames.COOKIE);
    }

    static CharSequence toLowerAscii(CharSequence name)
    {
        if (name instanceof AsciiString ascii) {
            return ascii.toLowerCase();
        }
        String str = name.toString();
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                return str.toLowerCase(Locale.ROOT);
            }
        }
        return str;
    }
}
