package io.airlift.jaxrs.netty.runtime;

import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.ext.RuntimeDelegate.HeaderDelegate;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class HeaderUtil
{
    private static final ConcurrentMap<Class<?>, Optional<HeaderDelegate<?>>> DELEGATES = new ConcurrentHashMap<>();

    private HeaderUtil() {}

    @SuppressWarnings("unchecked")
    public static String toHeaderString(Object value)
    {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        HeaderDelegate<Object> delegate = (HeaderDelegate<Object>) delegateFor(value.getClass());
        return delegate != null ? delegate.toString(value) : value.toString();
    }

    public static String mediaTypeToString(MediaType mediaType)
    {
        return toHeaderString(mediaType);
    }

    public static Date parseDate(String value)
    {
        HeaderDelegate<Date> delegate = delegateFor(Date.class);
        return delegate.fromString(value);
    }

    public static EntityTag parseEntityTag(String value)
    {
        HeaderDelegate<EntityTag> delegate = delegateFor(EntityTag.class);
        return delegate.fromString(value);
    }

    public static NewCookie parseNewCookie(String value)
    {
        HeaderDelegate<NewCookie> delegate = delegateFor(NewCookie.class);
        return delegate.fromString(value);
    }

    @SuppressWarnings("unchecked")
    private static <T> HeaderDelegate<T> delegateFor(Class<T> type)
    {
        return (HeaderDelegate<T>) DELEGATES.computeIfAbsent(type, clazz -> {
            try {
                return Optional.ofNullable(RuntimeDelegate.getInstance().createHeaderDelegate(clazz));
            }
            catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    public static List<String> splitOutsideQuotes(String value, char delimiter)
    {
        List<String> parts = new ArrayList<>();
        boolean inQuotes = false;
        boolean escaped = false;
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inQuotes) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inQuotes = !inQuotes;
                continue;
            }
            if (c == delimiter && !inQuotes) {
                parts.add(value.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(value.substring(start));
        return parts;
    }
}
