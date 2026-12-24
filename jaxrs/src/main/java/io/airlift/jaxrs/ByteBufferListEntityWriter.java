package io.airlift.jaxrs;

import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;

@Provider
@Produces(MediaType.WILDCARD)
public class ByteBufferListEntityWriter
        implements MessageBodyWriter<ByteBufferListEntity>
{
    @Override
    public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return ByteBufferListEntity.class.isAssignableFrom(type);
    }

    @Override
    public long getSize(ByteBufferListEntity entity, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return entity.totalBytes();
    }

    @Override
    public void writeTo(
            ByteBufferListEntity entity,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders,
            OutputStream entityStream)
            throws IOException
    {
        byte[] scratch = null;
        for (ByteBuffer buffer : entity.buffers()) {
            ByteBuffer duplicate = buffer.duplicate();
            int remaining = duplicate.remaining();
            if (remaining == 0) {
                continue;
            }
            if (duplicate.hasArray()) {
                entityStream.write(duplicate.array(), duplicate.arrayOffset() + duplicate.position(), remaining);
            }
            else {
                if (scratch == null) {
                    scratch = new byte[Math.min(remaining, 65_536)];
                }
                while (duplicate.hasRemaining()) {
                    int chunk = Math.min(duplicate.remaining(), scratch.length);
                    duplicate.get(scratch, 0, chunk);
                    entityStream.write(scratch, 0, chunk);
                }
            }
        }
    }
}
