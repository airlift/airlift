package io.airlift.jaxrs.netty.runtime;

import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

public final class CaseInsensitiveMultivaluedMap<V>
        implements MultivaluedMap<String, V>
{
    private final Map<String, List<V>> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    public CaseInsensitiveMultivaluedMap() {}

    public CaseInsensitiveMultivaluedMap(MultivaluedMap<String, V> other)
    {
        for (Entry<String, List<V>> entry : other.entrySet()) {
            map.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
    }

    @Override
    public void putSingle(String key, V value)
    {
        List<V> list = new ArrayList<>(1);
        list.add(value);
        map.put(key, list);
    }

    @Override
    public void add(String key, V value)
    {
        map.computeIfAbsent(key, _ -> new ArrayList<>(2)).add(value);
    }

    @Override
    public V getFirst(String key)
    {
        List<V> values = map.get(key);
        return (values == null || values.isEmpty()) ? null : values.getFirst();
    }

    @Override
    public void addAll(String key, V... newValues)
    {
        if (newValues == null || newValues.length == 0) {
            return;
        }
        List<V> list = map.computeIfAbsent(key, _ -> new ArrayList<>(newValues.length));
        for (V value : newValues) {
            list.add(value);
        }
    }

    @Override
    public void addAll(String key, List<V> valueList)
    {
        if (valueList == null || valueList.isEmpty()) {
            return;
        }
        map.computeIfAbsent(key, _ -> new ArrayList<>(valueList.size())).addAll(valueList);
    }

    @Override
    public void addFirst(String key, V value)
    {
        map.computeIfAbsent(key, _ -> new ArrayList<>(2)).addFirst(value);
    }

    @Override
    public boolean equalsIgnoreValueOrder(MultivaluedMap<String, V> otherMap)
    {
        if (this == otherMap) {
            return true;
        }
        if (size() != otherMap.size()) {
            return false;
        }
        for (Entry<String, List<V>> entry : entrySet()) {
            List<V> otherValues = otherMap.get(entry.getKey());
            if (otherValues == null || otherValues.size() != entry.getValue().size()) {
                return false;
            }
            if (!otherValues.containsAll(entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int size()
    {
        return map.size();
    }

    @Override
    public boolean isEmpty()
    {
        return map.isEmpty();
    }

    @Override
    public boolean containsKey(Object key)
    {
        return key instanceof String && map.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value)
    {
        return map.containsValue(value);
    }

    @Override
    public List<V> get(Object key)
    {
        return key instanceof String ? map.get(key) : null;
    }

    @Override
    public List<V> put(String key, List<V> value)
    {
        return map.put(key, value);
    }

    @Override
    public List<V> remove(Object key)
    {
        return key instanceof String ? map.remove(key) : null;
    }

    @Override
    public void putAll(Map<? extends String, ? extends List<V>> m)
    {
        map.putAll(m);
    }

    @Override
    public void clear()
    {
        map.clear();
    }

    @Override
    public Set<String> keySet()
    {
        return map.keySet();
    }

    @Override
    public Collection<List<V>> values()
    {
        return map.values();
    }

    @Override
    public Set<Entry<String, List<V>>> entrySet()
    {
        return map.entrySet();
    }

    @Override
    public boolean equals(Object o)
    {
        if (this == o) {
            return true;
        }
        if (!(o instanceof MultivaluedMap<?, ?> other)) {
            return false;
        }
        return map.equals(other);
    }

    @Override
    public int hashCode()
    {
        return Objects.hashCode(map);
    }

    @Override
    public String toString()
    {
        return map.toString();
    }
}
