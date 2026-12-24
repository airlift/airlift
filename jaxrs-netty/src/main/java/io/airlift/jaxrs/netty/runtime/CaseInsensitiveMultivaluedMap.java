package io.airlift.jaxrs.netty.runtime;

import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

public final class CaseInsensitiveMultivaluedMap<V>
        extends AbstractMultivaluedMap<String, V>
{
    public CaseInsensitiveMultivaluedMap()
    {
        super(new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
    }

    public CaseInsensitiveMultivaluedMap(MultivaluedMap<String, V> other)
    {
        super(new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
        for (Entry<String, List<V>> entry : other.entrySet()) {
            store.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
    }
}
