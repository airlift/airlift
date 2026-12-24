package io.airlift.jaxrs.netty.context;

import io.airlift.jaxrs.netty.runtime.CaseInsensitiveMultivaluedMap;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.Status;
import jakarta.ws.rs.core.Response.StatusType;

import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;

public final class NettyContainerResponseContext
        implements ContainerResponseContext
{
    private StatusType statusInfo;
    private final MultivaluedMap<String, Object> headers;
    private Object entity;
    private Type entityType;
    private Annotation[] entityAnnotations;
    private OutputStream entityStream;

    public NettyContainerResponseContext(Response response, Type fallbackGenericType, Annotation[] fallbackAnnotations)
    {
        requireNonNull(response, "response is null");
        this.statusInfo = response.getStatusInfo();
        this.headers = new CaseInsensitiveMultivaluedMap<>(response.getMetadata());
        Object rawEntity = response.getEntity();
        if (rawEntity instanceof GenericEntity<?> genericEntity) {
            this.entity = genericEntity.getEntity();
            this.entityType = genericEntity.getType();
        }
        else {
            this.entity = rawEntity;
            Type compatibleFallback = isCompatibleGenericType(fallbackGenericType, this.entity) ? fallbackGenericType : null;
            this.entityType = compatibleFallback != null ? compatibleFallback : (this.entity == null ? null : this.entity.getClass());
        }
        this.entityAnnotations = fallbackAnnotations == null ? new Annotation[0] : fallbackAnnotations.clone();
    }

    private static boolean isCompatibleGenericType(Type fallbackType, Object entity)
    {
        if (fallbackType == null || entity == null) {
            return false;
        }
        if (fallbackType instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            return raw.isInstance(entity);
        }
        if (fallbackType instanceof Class<?> raw) {
            return raw.isInstance(entity);
        }
        if (fallbackType instanceof GenericArrayType) {
            return entity.getClass().isArray();
        }
        return false;
    }

    @Override
    public int getStatus()
    {
        return statusInfo.getStatusCode();
    }

    @Override
    public void setStatus(int code)
    {
        Status known = Status.fromStatusCode(code);
        this.statusInfo = known != null ? known : new StatusType()
        {
            @Override
            public int getStatusCode()
            {
                return code;
            }

            @Override
            public Status.Family getFamily()
            {
                return Status.Family.familyOf(code);
            }

            @Override
            public String getReasonPhrase()
            {
                return "";
            }
        };
    }

    @Override
    public StatusType getStatusInfo()
    {
        return statusInfo;
    }

    @Override
    public void setStatusInfo(StatusType statusInfo)
    {
        this.statusInfo = requireNonNull(statusInfo, "statusInfo is null");
    }

    @Override
    public MultivaluedMap<String, Object> getHeaders()
    {
        return headers;
    }

    @Override
    public MultivaluedMap<String, String> getStringHeaders()
    {
        MultivaluedMap<String, String> result = new CaseInsensitiveMultivaluedMap<>();
        for (Map.Entry<String, List<Object>> entry : headers.entrySet()) {
            for (Object val : entry.getValue()) {
                result.add(entry.getKey(), HeaderUtil.toHeaderString(val));
            }
        }
        return result;
    }

    @Override
    public String getHeaderString(String name)
    {
        List<Object> values = headers.get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() == 1) {
            return HeaderUtil.toHeaderString(values.getFirst());
        }
        return values.stream().map(HeaderUtil::toHeaderString).collect(Collectors.joining(","));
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
    public Set<String> getAllowedMethods()
    {
        List<Object> values = headers.get(HttpHeaders.ALLOW);
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object value : values) {
            for (String token : value.toString().split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    @Override
    public Date getDate()
    {
        return getDateHeader(HttpHeaders.DATE);
    }

    @Override
    public Locale getLanguage()
    {
        Object val = headers.getFirst(HttpHeaders.CONTENT_LANGUAGE);
        if (val == null) {
            return null;
        }
        return val instanceof Locale locale ? locale : Locale.forLanguageTag(val.toString());
    }

    @Override
    public int getLength()
    {
        Object val = headers.getFirst(HttpHeaders.CONTENT_LENGTH);
        if (val == null) {
            return -1;
        }
        return val instanceof Number number ? number.intValue() : Integer.parseInt(val.toString());
    }

    @Override
    public MediaType getMediaType()
    {
        Object val = headers.getFirst(HttpHeaders.CONTENT_TYPE);
        if (val == null) {
            return null;
        }
        return val instanceof MediaType mediaType ? mediaType : MediaType.valueOf(val.toString());
    }

    @Override
    public Map<String, NewCookie> getCookies()
    {
        List<Object> values = headers.get(HttpHeaders.SET_COOKIE);
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        Map<String, NewCookie> cookies = new LinkedHashMap<>();
        for (Object val : values) {
            NewCookie cookie = val instanceof NewCookie nc ? nc : HeaderUtil.parseNewCookie(val.toString());
            cookies.put(cookie.getName(), cookie);
        }
        return cookies;
    }

    @Override
    public EntityTag getEntityTag()
    {
        Object val = headers.getFirst(HttpHeaders.ETAG);
        if (val == null) {
            return null;
        }
        return val instanceof EntityTag tag ? tag : HeaderUtil.parseEntityTag(val.toString());
    }

    @Override
    public Date getLastModified()
    {
        return getDateHeader(HttpHeaders.LAST_MODIFIED);
    }

    private Date getDateHeader(String header)
    {
        Object val = headers.getFirst(header);
        if (val == null) {
            return null;
        }
        return val instanceof Date date ? date : HeaderUtil.parseDate(val.toString());
    }

    @Override
    public URI getLocation()
    {
        Object val = headers.getFirst(HttpHeaders.LOCATION);
        if (val == null) {
            return null;
        }
        return val instanceof URI uri ? uri : URI.create(val.toString());
    }

    @Override
    public Set<Link> getLinks()
    {
        List<Object> values = headers.get(HttpHeaders.LINK);
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<Link> links = new LinkedHashSet<>();
        for (Object value : values) {
            if (value instanceof Link link) {
                links.add(link);
            }
            else if (value != null) {
                for (String part : splitLinkHeader(value.toString())) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        links.add(Link.valueOf(trimmed));
                    }
                }
            }
        }
        return links;
    }

    private static List<String> splitLinkHeader(String value)
    {
        List<String> parts = new ArrayList<>();
        boolean inQuotes = false;
        boolean escaped = false;
        boolean inAngleBrackets = false;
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
            if (c == '"' && !inAngleBrackets) {
                inQuotes = !inQuotes;
                continue;
            }
            if (!inQuotes) {
                if (c == '<') {
                    inAngleBrackets = true;
                }
                else if (c == '>') {
                    inAngleBrackets = false;
                }
                else if (c == ',' && !inAngleBrackets) {
                    parts.add(value.substring(start, i));
                    start = i + 1;
                }
            }
        }
        parts.add(value.substring(start));
        return parts;
    }

    @Override
    public boolean hasLink(String relation)
    {
        return getLink(relation) != null;
    }

    @Override
    public Link getLink(String relation)
    {
        if (relation == null) {
            return null;
        }
        for (Link link : getLinks()) {
            if (link.getRels().contains(relation)) {
                return link;
            }
        }
        return null;
    }

    @Override
    public Link.Builder getLinkBuilder(String relation)
    {
        Link link = getLink(relation);
        return link == null ? null : Link.fromLink(link);
    }

    @Override
    public boolean hasEntity()
    {
        return entity != null;
    }

    @Override
    public Object getEntity()
    {
        return entity;
    }

    @Override
    public Class<?> getEntityClass()
    {
        return entity == null ? null : entity.getClass();
    }

    @Override
    public Type getEntityType()
    {
        return entityType;
    }

    @Override
    public void setEntity(Object entity)
    {
        if (entity instanceof GenericEntity<?> genericEntity) {
            this.entity = genericEntity.getEntity();
            this.entityType = genericEntity.getType();
        }
        else {
            this.entity = entity;
            this.entityType = entity == null ? null : entity.getClass();
        }
    }

    @Override
    public void setEntity(Object entity, Annotation[] annotations, MediaType mediaType)
    {
        setEntity(entity);
        this.entityAnnotations = annotations == null ? new Annotation[0] : annotations.clone();
        if (mediaType != null) {
            headers.putSingle(HttpHeaders.CONTENT_TYPE, mediaType);
        }
    }

    @Override
    public Annotation[] getEntityAnnotations()
    {
        return entityAnnotations == null ? new Annotation[0] : entityAnnotations.clone();
    }

    @Override
    public OutputStream getEntityStream()
    {
        return entityStream;
    }

    @Override
    public void setEntityStream(OutputStream outputStream)
    {
        this.entityStream = outputStream;
    }
}
