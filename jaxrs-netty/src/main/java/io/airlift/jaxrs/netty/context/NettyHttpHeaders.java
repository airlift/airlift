package io.airlift.jaxrs.netty.context;

import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

public final class NettyHttpHeaders
        implements jakarta.ws.rs.core.HttpHeaders
{
    private final HttpHeaders nettyHeaders;
    private LiveNettyHeadersMap liveMap;
    private int mutationVersion;
    private int cachedCookiesVersion = -1;
    private List<String> cachedCookieRaw;
    private Map<String, Cookie> cachedCookies;
    private int cachedAcceptVersion = -1;
    private String cachedAcceptRaw;
    private List<MediaType> cachedAcceptableMediaTypes;

    public NettyHttpHeaders(HttpHeaders nettyHeaders)
    {
        this.nettyHeaders = requireNonNull(nettyHeaders, "nettyHeaders is null");
    }

    @Override
    public List<String> getRequestHeader(String name)
    {
        List<String> values = nettyHeaders.getAll(name);
        return values == null ? List.of() : values;
    }

    @Override
    public String getHeaderString(String name)
    {
        List<String> values = nettyHeaders.getAll(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() == 1) {
            return values.getFirst();
        }
        return String.join(",", values);
    }

    @Override
    public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate)
    {
        String value = getHeaderString(name);
        if (value == null) {
            return false;
        }
        for (String part : value.split(valueSeparatorRegex)) {
            if (valuePredicate.test(part.trim())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public MultivaluedMap<String, String> getRequestHeaders()
    {
        if (liveMap == null) {
            liveMap = new LiveNettyHeadersMap();
        }
        return liveMap;
    }

    @Override
    public List<MediaType> getAcceptableMediaTypes()
    {
        String accept = getHeaderString(HttpHeaderNames.ACCEPT.toString());
        if (cachedAcceptableMediaTypes == null || cachedAcceptVersion != mutationVersion || !Objects.equals(cachedAcceptRaw, accept)) {
            if (accept == null || accept.isBlank()) {
                cachedAcceptableMediaTypes = List.of(MediaType.WILDCARD_TYPE);
            }
            else {
                cachedAcceptableMediaTypes = Collections.unmodifiableList(parseAcceptableMediaTypes(accept));
            }
            cachedAcceptRaw = accept;
            cachedAcceptVersion = mutationVersion;
        }
        return cachedAcceptableMediaTypes;
    }

    @Override
    public List<Locale> getAcceptableLanguages()
    {
        String header = getHeaderString(HttpHeaderNames.ACCEPT_LANGUAGE.toString());
        if (header == null || header.isBlank()) {
            return List.of(Locale.of("*"));
        }

        record WeightedLocale(Locale locale, double q, int order) {}

        List<WeightedLocale> weighted = new ArrayList<>();
        int order = 0;
        for (String token : HeaderUtil.splitOutsideQuotes(header, ',')) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String tag = trimmed;
            double q = 1.0;
            int semi = trimmed.indexOf(';');
            if (semi >= 0) {
                tag = trimmed.substring(0, semi).trim();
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
            if (tag.isEmpty() || q <= 0.0) {
                continue;
            }
            Locale locale = "*".equals(tag) ? Locale.of("*") : Locale.forLanguageTag(tag);
            weighted.add(new WeightedLocale(locale, q, order++));
        }
        if (weighted.isEmpty()) {
            return List.of();
        }
        weighted.sort(Comparator.comparingDouble(WeightedLocale::q).reversed().thenComparingInt(WeightedLocale::order));
        List<Locale> result = new ArrayList<>(weighted.size());
        for (WeightedLocale wl : weighted) {
            result.add(wl.locale());
        }
        return Collections.unmodifiableList(result);
    }

    @Override
    public MediaType getMediaType()
    {
        String value = nettyHeaders.get(HttpHeaderNames.CONTENT_TYPE);
        return value == null ? null : MediaType.valueOf(value);
    }

    @Override
    public Locale getLanguage()
    {
        String value = nettyHeaders.get(HttpHeaderNames.CONTENT_LANGUAGE);
        return value == null ? null : Locale.forLanguageTag(value);
    }

    @Override
    public Map<String, Cookie> getCookies()
    {
        List<String> cookieHeaders = nettyHeaders.getAll(HttpHeaderNames.COOKIE);
        if (cachedCookies == null || cachedCookiesVersion != mutationVersion || !Objects.equals(cachedCookieRaw, cookieHeaders)) {
            if (cookieHeaders == null || cookieHeaders.isEmpty()) {
                cachedCookies = Map.of();
                cachedCookieRaw = List.of();
            }
            else {
                Map<String, Cookie> cookies = new LinkedHashMap<>();
                for (String header : cookieHeaders) {
                    for (io.netty.handler.codec.http.cookie.Cookie decoded : ServerCookieDecoder.STRICT.decode(header)) {
                        cookies.put(decoded.name(), new Cookie.Builder(decoded.name()).value(decoded.value()).build());
                    }
                }
                cachedCookies = Collections.unmodifiableMap(cookies);
                cachedCookieRaw = List.copyOf(cookieHeaders);
            }
            cachedCookiesVersion = mutationVersion;
        }
        return cachedCookies;
    }

    @Override
    public Date getDate()
    {
        String value = nettyHeaders.get(HttpHeaderNames.DATE);
        return value == null ? null : HeaderUtil.parseDate(value);
    }

    @Override
    public int getLength()
    {
        String value = nettyHeaders.get(HttpHeaderNames.CONTENT_LENGTH);
        if (value == null) {
            return -1;
        }
        try {
            return Integer.parseInt(value.trim());
        }
        catch (NumberFormatException e) {
            return -1;
        }
    }

    private static List<MediaType> parseAcceptableMediaTypes(String accept)
    {
        record WeightedType(MediaType mediaType, double quality, int specificity, int paramCount) {}

        List<WeightedType> weighted = new ArrayList<>();
        for (String token : HeaderUtil.splitOutsideQuotes(accept, ',')) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("*".equals(trimmed)) {
                trimmed = "*/*";
            }
            else if (trimmed.startsWith("*;")) {
                trimmed = "*/*" + trimmed.substring(1);
            }
            MediaType mt = MediaType.valueOf(trimmed);
            double q = 1.0;
            String qParam = mt.getParameters().get("q");
            if (qParam != null) {
                try {
                    q = Double.parseDouble(qParam);
                }
                catch (NumberFormatException ignored) {
                    q = 1.0;
                }
            }
            int specificity = (mt.isWildcardType() ? 0 : 2) + (mt.isWildcardSubtype() ? 0 : 1);
            int nonQParams = mt.getParameters().size() - (qParam != null ? 1 : 0);
            weighted.add(new WeightedType(mt, q, specificity, nonQParams));
        }
        weighted.sort((a, b) -> {
            int cmp = Double.compare(b.quality(), a.quality());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(b.specificity(), a.specificity());
            return cmp != 0 ? cmp : Integer.compare(b.paramCount(), a.paramCount());
        });
        List<MediaType> result = new ArrayList<>(weighted.size());
        for (WeightedType wt : weighted) {
            result.add(wt.mediaType());
        }
        return result;
    }

    private final class LiveNettyHeadersMap
            extends AbstractMap<String, List<String>>
            implements MultivaluedMap<String, String>
    {
        @Override
        public void putSingle(String key, String value)
        {
            requireNonNull(key, "key is null");
            mutationVersion++;
            if (value == null) {
                nettyHeaders.remove(key);
            }
            else {
                nettyHeaders.set(key, value);
            }
        }

        @Override
        public void add(String key, String value)
        {
            requireNonNull(key, "key is null");
            mutationVersion++;
            if (value != null) {
                nettyHeaders.add(key, value);
            }
        }

        @Override
        public String getFirst(String key)
        {
            return key == null ? null : nettyHeaders.get(key);
        }

        @Override
        public void addAll(String key, String... newValues)
        {
            requireNonNull(key, "key is null");
            requireNonNull(newValues, "newValues is null");
            mutationVersion++;
            for (String v : newValues) {
                if (v != null) {
                    nettyHeaders.add(key, v);
                }
            }
        }

        @Override
        public void addAll(String key, List<String> valueList)
        {
            requireNonNull(key, "key is null");
            requireNonNull(valueList, "valueList is null");
            mutationVersion++;
            for (String v : valueList) {
                if (v != null) {
                    nettyHeaders.add(key, v);
                }
            }
        }

        @Override
        public void addFirst(String key, String value)
        {
            requireNonNull(key, "key is null");
            mutationVersion++;
            List<String> existing = nettyHeaders.getAll(key);
            List<String> updated = new ArrayList<>(existing.size() + 1);
            if (value != null) {
                updated.add(value);
            }
            updated.addAll(existing);
            nettyHeaders.set(key, updated);
        }

        @Override
        public boolean equalsIgnoreValueOrder(MultivaluedMap<String, String> otherMap)
        {
            if (this == otherMap) {
                return true;
            }
            if (otherMap == null || size() != otherMap.size()) {
                return false;
            }
            for (String key : keySet()) {
                List<String> mine = get(key);
                List<String> theirs = otherMap.get(key);
                if (theirs == null || !equalCounts(mine, theirs)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean equalCounts(List<String> first, List<String> second)
        {
            if (first.size() != second.size()) {
                return false;
            }
            Map<String, Integer> counts = new HashMap<>(first.size());
            for (String value : first) {
                counts.merge(value, 1, Integer::sum);
            }
            for (String value : second) {
                Integer remaining = counts.get(value);
                if (remaining == null) {
                    return false;
                }
                if (remaining == 1) {
                    counts.remove(value);
                }
                else {
                    counts.put(value, remaining - 1);
                }
            }
            return counts.isEmpty();
        }

        @Override
        public List<String> get(Object key)
        {
            if (!(key instanceof String name) || !nettyHeaders.contains(name)) {
                return null;
            }
            return new LiveHeaderValueList(name);
        }

        @Override
        public boolean containsKey(Object key)
        {
            return key instanceof String name && nettyHeaders.contains(name);
        }

        @Override
        public List<String> put(String key, List<String> value)
        {
            requireNonNull(key, "key is null");
            List<String> previous = nettyHeaders.contains(key) ? new ArrayList<>(nettyHeaders.getAll(key)) : null;
            mutationVersion++;
            if (value == null || value.isEmpty()) {
                nettyHeaders.remove(key);
            }
            else {
                nettyHeaders.set(key, value);
            }
            return previous;
        }

        @Override
        public List<String> remove(Object key)
        {
            if (!(key instanceof String name) || !nettyHeaders.contains(name)) {
                return null;
            }
            List<String> previous = new ArrayList<>(nettyHeaders.getAll(name));
            mutationVersion++;
            nettyHeaders.remove(name);
            return previous;
        }

        @Override
        public void clear()
        {
            mutationVersion++;
            nettyHeaders.clear();
        }

        @Override
        public int size()
        {
            return nettyHeaders.names().size();
        }

        @Override
        public Set<Entry<String, List<String>>> entrySet()
        {
            return new AbstractSet<>()
            {
                @Override
                public Iterator<Entry<String, List<String>>> iterator()
                {
                    List<String> names = new ArrayList<>(nettyHeaders.names());
                    Iterator<String> it = names.iterator();
                    return new Iterator<>()
                    {
                        private String last;

                        @Override
                        public boolean hasNext()
                        {
                            return it.hasNext();
                        }

                        @Override
                        public Entry<String, List<String>> next()
                        {
                            last = it.next();
                            String name = last;
                            return new Entry<>()
                            {
                                @Override
                                public String getKey()
                                {
                                    return name;
                                }

                                @Override
                                public List<String> getValue()
                                {
                                    return new LiveHeaderValueList(name);
                                }

                                @Override
                                public List<String> setValue(List<String> value)
                                {
                                    return put(name, value);
                                }

                                @Override
                                public boolean equals(Object o)
                                {
                                    return o instanceof Entry<?, ?> e
                                            && Objects.equals(name, e.getKey())
                                            && Objects.equals(getValue(), e.getValue());
                                }

                                @Override
                                public int hashCode()
                                {
                                    return Objects.hashCode(name) ^ Objects.hashCode(getValue());
                                }
                            };
                        }

                        @Override
                        public void remove()
                        {
                            if (last == null) {
                                throw new IllegalStateException();
                            }
                            mutationVersion++;
                            nettyHeaders.remove(last);
                            last = null;
                        }
                    };
                }

                @Override
                public int size()
                {
                    return nettyHeaders.names().size();
                }
            };
        }
    }

    private final class LiveHeaderValueList
            extends AbstractList<String>
    {
        private final String name;

        LiveHeaderValueList(String name)
        {
            this.name = name;
        }

        @Override
        public String get(int index)
        {
            return nettyHeaders.getAll(name).get(index);
        }

        @Override
        public int size()
        {
            return nettyHeaders.getAll(name).size();
        }

        @Override
        public boolean add(String value)
        {
            mutationVersion++;
            nettyHeaders.add(name, value);
            return true;
        }

        @Override
        public String set(int index, String element)
        {
            List<String> copy = new ArrayList<>(nettyHeaders.getAll(name));
            String old = copy.set(index, element);
            mutationVersion++;
            nettyHeaders.set(name, copy);
            return old;
        }

        @Override
        public void add(int index, String element)
        {
            List<String> copy = new ArrayList<>(nettyHeaders.getAll(name));
            copy.add(index, element);
            mutationVersion++;
            nettyHeaders.set(name, copy);
        }

        @Override
        public String remove(int index)
        {
            List<String> copy = new ArrayList<>(nettyHeaders.getAll(name));
            String old = copy.remove(index);
            mutationVersion++;
            if (copy.isEmpty()) {
                nettyHeaders.remove(name);
            }
            else {
                nettyHeaders.set(name, copy);
            }
            return old;
        }

        @Override
        public void clear()
        {
            mutationVersion++;
            nettyHeaders.remove(name);
        }
    }
}
