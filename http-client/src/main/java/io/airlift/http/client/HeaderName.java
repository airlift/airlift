package io.airlift.http.client;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpHeader;

import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

public final class HeaderName
{
    private static final HeaderName[] KNOWN_BY_ORDINAL;

    static {
        HttpHeader[] values = HttpHeader.values();
        KNOWN_BY_ORDINAL = new HeaderName[values.length];
        for (HttpHeader header : values) {
            KNOWN_BY_ORDINAL[header.ordinal()] = new HeaderName(header.lowerCaseName());
        }
    }

    private final String lowerCase;

    @JsonCreator
    public static HeaderName of(String value)
    {
        // HttpHeader.CACHE matches case-insensitively, so known names skip the toLowerCase copy
        HttpHeader header = HttpHeader.CACHE.get(value);
        if (header != null) {
            return KNOWN_BY_ORDINAL[header.ordinal()];
        }
        return new HeaderName(value.toLowerCase(ENGLISH));
    }

    static HeaderName of(HttpField httpField)
    {
        HttpHeader header = httpField.getHeader();
        if (header != null) {
            return KNOWN_BY_ORDINAL[header.ordinal()];
        }
        return new HeaderName(httpField.getLowerCaseName());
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
