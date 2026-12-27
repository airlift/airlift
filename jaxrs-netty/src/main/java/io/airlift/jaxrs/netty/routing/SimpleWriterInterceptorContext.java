package io.airlift.jaxrs.netty.routing;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class SimpleWriterInterceptorContext
        implements WriterInterceptorContext
{
    @FunctionalInterface
    public interface TerminalWriter
    {
        void write(Object entity, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType, MultivaluedMap<String, Object> headers, OutputStream outputStream)
                throws IOException;
    }

    private final List<WriterInterceptor> interceptors;
    private final TerminalWriter terminalWriter;
    private final MultivaluedMap<String, Object> headers;
    private final Map<String, Object> properties;

    private int index;
    private Object entity;
    private Class<?> type;
    private Type genericType;
    private Annotation[] annotations;
    private MediaType mediaType;
    private OutputStream outputStream;

    public SimpleWriterInterceptorContext(
            List<WriterInterceptor> interceptors,
            TerminalWriter terminalWriter,
            Object entity,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType,
            MultivaluedMap<String, Object> headers,
            OutputStream outputStream,
            Map<String, Object> initialProperties)
    {
        this.interceptors = interceptors;
        this.terminalWriter = terminalWriter;
        this.entity = entity;
        this.type = type;
        this.genericType = genericType;
        this.annotations = annotations == null ? new Annotation[0] : annotations;
        this.mediaType = mediaType;
        this.headers = headers;
        this.outputStream = outputStream;
        this.properties = initialProperties == null ? new HashMap<>(4) : new HashMap<>(initialProperties);
    }

    @Override
    public void proceed()
            throws IOException, WebApplicationException
    {
        if (index < interceptors.size()) {
            WriterInterceptor next = interceptors.get(index++);
            next.aroundWriteTo(this);
        }
        else {
            terminalWriter.write(entity, type, genericType, annotations, mediaType, headers, outputStream);
        }
    }

    @Override
    public Object getEntity()
    {
        return entity;
    }

    @Override
    public void setEntity(Object entity)
    {
        this.entity = entity;
    }

    @Override
    public OutputStream getOutputStream()
    {
        return outputStream;
    }

    @Override
    public void setOutputStream(OutputStream os)
    {
        this.outputStream = os;
    }

    @Override
    public MultivaluedMap<String, Object> getHeaders()
    {
        return headers;
    }

    @Override
    public Object getProperty(String name)
    {
        return properties.get(name);
    }

    @Override
    public Collection<String> getPropertyNames()
    {
        return Collections.unmodifiableSet(properties.keySet());
    }

    @Override
    public void setProperty(String name, Object object)
    {
        if (object == null) {
            properties.remove(name);
        }
        else {
            properties.put(name, object);
        }
    }

    @Override
    public void removeProperty(String name)
    {
        properties.remove(name);
    }

    @Override
    public Annotation[] getAnnotations()
    {
        return annotations;
    }

    @Override
    public void setAnnotations(Annotation[] annotations)
    {
        this.annotations = annotations == null ? new Annotation[0] : annotations;
    }

    @Override
    public Class<?> getType()
    {
        return type;
    }

    @Override
    public void setType(Class<?> type)
    {
        this.type = type;
    }

    @Override
    public Type getGenericType()
    {
        return genericType;
    }

    @Override
    public void setGenericType(Type genericType)
    {
        this.genericType = genericType;
    }

    @Override
    public MediaType getMediaType()
    {
        return mediaType;
    }

    @Override
    public void setMediaType(MediaType mediaType)
    {
        this.mediaType = mediaType;
    }
}
