package io.airlift.http.client;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpHeader;

import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

public final class HeaderName
{
    private static final HeaderName[] BY_JETTY_HEADER;

    static {
        HttpHeader[] values = HttpHeader.values();
        BY_JETTY_HEADER = new HeaderName[values.length];
        for (int i = 0; i < values.length; i++) {
            BY_JETTY_HEADER[i] = new HeaderName(values[i].lowerCaseName());
        }
    }

    private final String lowerCase;

    @JsonCreator
    public static HeaderName of(String value)
    {
        return new HeaderName(value.toLowerCase(ENGLISH));
    }

    // Visible only to the Response interface
    static HeaderName of(HttpField httpField)
    {
        HttpHeader header = httpField.getHeader();
        if (header != null) {
            return BY_JETTY_HEADER[header.ordinal()];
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
