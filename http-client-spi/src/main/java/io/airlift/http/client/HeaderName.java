package io.airlift.http.client;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.google.common.net.HttpHeaders;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

public final class HeaderName
{
    private static final Map<String, HeaderName> KNOWN_HEADERS;

    static {
        Map<String, HeaderName> byString = new HashMap<>(512);
        for (Field field : HttpHeaders.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                try {
                    String canonical = (String) field.get(null);
                    String lower = canonical.toLowerCase(ENGLISH);
                    HeaderName headerName = new HeaderName(lower);
                    byString.put(lower, headerName);
                    byString.put(canonical, headerName);
                }
                catch (IllegalAccessException ignored) {
                }
            }
        }
        KNOWN_HEADERS = Map.copyOf(byString);
    }

    private final String lowerCase;

    @JsonCreator
    public static HeaderName of(String value)
    {
        requireNonNull(value, "value is null");
        HeaderName cached = KNOWN_HEADERS.get(value);
        if (cached != null) {
            return cached;
        }
        String lower = value.toLowerCase(ENGLISH);
        cached = KNOWN_HEADERS.get(lower);
        return cached != null ? cached : new HeaderName(lower);
    }

    public static HeaderName of(CharSequence value)
    {
        requireNonNull(value, "value is null");
        return of(value.toString());
    }

    private HeaderName(String lowerCase)
    {
        this.lowerCase = requireNonNull(lowerCase, "lowerCase is null");
    }

    @Override
    public boolean equals(Object obj)
    {
        if (this == obj) {
            return true;
        }
        if ((obj == null) || (getClass() != obj.getClass())) {
            return false;
        }
        HeaderName other = (HeaderName) obj;
        return lowerCase.equals(other.lowerCase);
    }

    @Override
    public int hashCode()
    {
        return lowerCase.hashCode();
    }

    @Override
    @JsonValue
    public String toString()
    {
        return lowerCase;
    }
}
