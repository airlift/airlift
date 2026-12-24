package io.airlift.jaxrs.netty;

import io.airlift.jaxrs.ByteBufferListEntity;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyContainerResponseContext;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.MethodNotAllowed;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotAcceptable;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotFound;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.OptionsMatch;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.UnsupportedMediaType;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.routing.SimpleWriterInterceptorContext;
import io.airlift.log.Logger;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.WriterInterceptor;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;

final class JaxrsEntitySerializer
{
    private JaxrsEntitySerializer() {}

    record PreparedResponse(
            NettyContainerResponseContext responseContext,
            Object entity,
            MediaType effectiveMediaType,
            OutputStream entityStream,
            boolean streamReplacedByFilter,
            List<WriterInterceptor> writerInterceptors) {}

    static boolean runRequestFilters(List<ContainerRequestFilter> filters, NettyContainerRequestContext requestContext)
            throws IOException
    {
        for (ContainerRequestFilter filter : filters) {
            filter.filter(requestContext);
            if (requestContext.isAborted()) {
                return true;
            }
        }
        return false;
    }

    static PreparedResponse prepareResponse(
            ProviderRegistry providers,
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            OutputStream baseStream)
            throws IOException
    {
        Type fallbackType = invoker == null ? null : invoker.getGenericReturnType();
        Annotation[] fallbackAnnotations = invoker == null ? new Annotation[0] : invoker.getMethodAnnotations();
        NettyContainerResponseContext responseContext = new NettyContainerResponseContext(response, fallbackType, fallbackAnnotations);
        responseContext.setEntityStream(baseStream);

        List<ContainerResponseFilter> responseFilters = invoker != null ? invoker.getResponseFilters() : providers.getResponseFilters();
        for (ContainerResponseFilter filter : responseFilters) {
            filter.filter(requestContext, responseContext);
        }

        Object entity = responseContext.getEntity();
        MediaType effectiveMediaType = resolveResponseMediaType(responseContext, invoker, negotiatedMediaType, entity);
        boolean headRequest = "HEAD".equalsIgnoreCase(requestContext.getMethod());
        if (effectiveMediaType != null
                && !responseContext.getHeaders().containsKey(HttpHeaders.CONTENT_TYPE)
                && shouldEmitContentType(entity, headRequest, responseContext.getStatus(), invoker, negotiatedMediaType)) {
            responseContext.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, effectiveMediaType);
        }

        OutputStream entityStream = responseContext.getEntityStream() != null ? responseContext.getEntityStream() : baseStream;
        boolean streamReplacedByFilter = entityStream != baseStream;
        List<WriterInterceptor> writerInterceptors = invoker != null ? invoker.getWriterInterceptors() : providers.getWriterInterceptors();
        return new PreparedResponse(responseContext, entity, effectiveMediaType, entityStream, streamReplacedByFilter, writerInterceptors);
    }

    static boolean shouldEmitContentType(
            Object entity,
            boolean headRequest,
            int status,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType)
    {
        if (entity != null) {
            return true;
        }
        if (!headRequest || status < 200 || status >= 300 || status == 204) {
            return false;
        }
        if (negotiatedMediaType != null && !negotiatedMediaType.isWildcardType() && !negotiatedMediaType.isWildcardSubtype()) {
            return true;
        }
        if (invoker != null && !invoker.getProduces().isEmpty()) {
            MediaType defaultProduces = invoker.getDefaultProduceMediaType();
            return !defaultProduces.isWildcardType() && !defaultProduces.isWildcardSubtype();
        }
        return false;
    }

    static MediaType resolveMediaType(
            MediaType explicitMediaType,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Object entity)
    {
        if (explicitMediaType != null) {
            return explicitMediaType;
        }
        if (negotiatedMediaType != null && !negotiatedMediaType.isWildcardType() && !negotiatedMediaType.isWildcardSubtype()) {
            return negotiatedMediaType;
        }
        if (negotiatedMediaType != null) {
            return concreteForWildcard(negotiatedMediaType, entity);
        }
        if (invoker != null && !invoker.getProduces().isEmpty()) {
            MediaType defaultProduces = invoker.getDefaultProduceMediaType();
            return (defaultProduces.isWildcardType() || defaultProduces.isWildcardSubtype())
                    ? concreteForWildcard(defaultProduces, entity)
                    : defaultProduces;
        }
        if (entity instanceof String) {
            return MediaType.TEXT_PLAIN_TYPE;
        }
        if (entity instanceof byte[] || entity instanceof ByteBufferListEntity || entity instanceof ByteBuffer) {
            return MediaType.APPLICATION_OCTET_STREAM_TYPE;
        }
        return MediaType.APPLICATION_JSON_TYPE;
    }

    static MediaType concreteForWildcard(MediaType range, Object entity)
    {
        if (!range.isWildcardType() && range.isWildcardSubtype()) {
            if ("text".equalsIgnoreCase(range.getType())) {
                return MediaType.TEXT_PLAIN_TYPE;
            }
            if ("application".equalsIgnoreCase(range.getType())) {
                return entity instanceof byte[] || entity instanceof ByteBufferListEntity || entity instanceof ByteBuffer
                        ? MediaType.APPLICATION_OCTET_STREAM_TYPE
                        : MediaType.APPLICATION_JSON_TYPE;
            }
            return new MediaType(range.getType(), "octet-stream", range.getParameters());
        }
        if (entity instanceof String) {
            return MediaType.TEXT_PLAIN_TYPE;
        }
        if (entity instanceof byte[] || entity instanceof ByteBufferListEntity || entity instanceof ByteBuffer) {
            return MediaType.APPLICATION_OCTET_STREAM_TYPE;
        }
        return MediaType.APPLICATION_JSON_TYPE;
    }

    static Response normalizeResult(Object result)
    {
        if (result instanceof Response response) {
            return response;
        }
        return result == null ? Response.noContent().build() : Response.ok(result).build();
    }

    static Throwable unwrapCompletionException(Throwable throwable)
    {
        return (throwable instanceof CompletionException && throwable.getCause() != null)
                ? throwable.getCause()
                : throwable;
    }

    @SuppressWarnings("unchecked")
    static Optional<Response> findMappedExceptionResponse(ProviderRegistry providers, Throwable throwable)
    {
        Throwable unwrapped = unwrapCompletionException(throwable);
        if (unwrapped instanceof WebApplicationException wae && wae.getResponse() != null && wae.getResponse().hasEntity()) {
            return Optional.of(wae.getResponse());
        }
        Optional<ExceptionMapper<Throwable>> mapper = providers.findExceptionMapper((Class<Throwable>) unwrapped.getClass());
        if (mapper.isPresent()) {
            try {
                Response mapped = mapper.orElseThrow().toResponse(unwrapped);
                return Optional.of(mapped == null ? Response.noContent().build() : mapped);
            }
            catch (Throwable mapperFailure) {
                return Optional.empty();
            }
        }
        if (unwrapped instanceof WebApplicationException wae && wae.getResponse() != null) {
            return Optional.of(wae.getResponse());
        }
        return Optional.empty();
    }

    static Response mapException(ProviderRegistry providers, Throwable throwable, boolean showStackTrace, Logger log)
    {
        Optional<Response> mapped = findMappedExceptionResponse(providers, throwable);
        if (mapped.isPresent()) {
            return mapped.orElseThrow();
        }
        return internalServerErrorResponse(unwrapCompletionException(throwable), showStackTrace, log);
    }

    static Response internalServerErrorResponse(Throwable throwable, boolean showStackTrace, Logger log)
    {
        log.error(throwable, "Unhandled exception while processing request");
        String body;
        if (showStackTrace) {
            StringWriter sw = new StringWriter();
            throwable.printStackTrace(new PrintWriter(sw));
            body = sw.toString();
        }
        else {
            body = "Internal Server Error";
        }
        return Response.serverError()
                .type(MediaType.TEXT_PLAIN_TYPE)
                .entity(body)
                .build();
    }

    static Response toRouteErrorResponse(RouteMatch match)
    {
        return switch (match) {
            case NotFound _ -> Response.status(Response.Status.NOT_FOUND).build();
            case OptionsMatch options -> Response.ok().allow(options.allowedMethods()).build();
            case MethodNotAllowed mna -> Response.status(Response.Status.METHOD_NOT_ALLOWED).allow(mna.allowedMethods()).build();
            case UnsupportedMediaType _ -> Response.status(Response.Status.UNSUPPORTED_MEDIA_TYPE).build();
            case NotAcceptable _ -> Response.status(Response.Status.NOT_ACCEPTABLE).build();
            case Matched _ -> Response.serverError().build();
        };
    }

    static MediaType resolveResponseMediaType(
            NettyContainerResponseContext responseContext,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Object entity)
    {
        return resolveMediaType(responseContext.getMediaType(), invoker, negotiatedMediaType, entity);
    }

    static void writeEntityThroughInterceptors(
            ProviderRegistry providers,
            Object entity,
            NettyContainerRequestContext requestContext,
            NettyContainerResponseContext responseContext,
            ResourceMethodInvoker invoker,
            MediaType mediaType,
            OutputStream initialStream,
            List<WriterInterceptor> writerInterceptors,
            boolean streamReplacedByFilter)
            throws IOException
    {
        if (writerInterceptors.isEmpty()) {
            Throwable primary = null;
            try {
                writeEntityToStream(providers, entity, responseContext, invoker, mediaType, initialStream);
                if (streamReplacedByFilter) {
                    initialStream.flush();
                }
            }
            catch (Throwable t) {
                primary = t;
                throw t;
            }
            finally {
                if (streamReplacedByFilter) {
                    closeQuietly(initialStream, primary);
                }
            }
            return;
        }

        Class<?> entityClass = entity.getClass();
        Type genericType = responseContext.getEntityType() != null ? responseContext.getEntityType() : entityClass;
        Annotation[] annotations = responseContext.getEntityAnnotations();
        MediaType effectiveType = mediaType == null ? MediaType.APPLICATION_OCTET_STREAM_TYPE : mediaType;

        SimpleWriterInterceptorContext interceptorContext = new SimpleWriterInterceptorContext(
                writerInterceptors,
                (e, type, gType, anns, mt, _, out) -> writeEntityToStream(providers, e, type, gType, anns, responseContext, invoker, mt, out),
                entity,
                entityClass,
                genericType,
                annotations,
                effectiveType,
                responseContext.getHeaders(),
                initialStream,
                requestContext.getPropertiesMap());
        Throwable primary = null;
        try {
            interceptorContext.proceed();
            OutputStream finalStream = interceptorContext.getOutputStream();
            if (streamReplacedByFilter || finalStream != initialStream) {
                finalStream.flush();
            }
        }
        catch (Throwable t) {
            primary = t;
            throw t;
        }
        finally {
            OutputStream finalStream = interceptorContext.getOutputStream();
            if (finalStream != null && (streamReplacedByFilter || finalStream != initialStream)) {
                closeQuietly(finalStream, primary);
            }
            else if (streamReplacedByFilter) {
                closeQuietly(initialStream, primary);
            }
        }
    }

    private static void closeQuietly(OutputStream stream, Throwable primary)
    {
        try {
            stream.close();
        }
        catch (Throwable closeError) {
            if (primary != null) {
                primary.addSuppressed(closeError);
            }
            else if (closeError instanceof IOException ioe) {
                throw new UncheckedIOException(ioe);
            }
            else if (closeError instanceof RuntimeException re) {
                throw re;
            }
            else if (closeError instanceof Error err) {
                throw err;
            }
        }
    }

    static void writeEntityToStream(
            ProviderRegistry providers,
            Object entity,
            NettyContainerResponseContext responseContext,
            ResourceMethodInvoker invoker,
            MediaType mediaType,
            OutputStream out)
            throws IOException
    {
        Class<?> entityClass = entity.getClass();
        Type genericType = responseContext.getEntityType() != null ? responseContext.getEntityType() : entityClass;
        Annotation[] annotations = responseContext.getEntityAnnotations();
        writeEntityToStream(providers, entity, entityClass, genericType, annotations, responseContext, invoker, mediaType, out);
    }

    @SuppressWarnings("unchecked")
    static void writeEntityToStream(
            ProviderRegistry providers,
            Object entity,
            Class<?> declaredType,
            Type declaredGenericType,
            Annotation[] declaredAnnotations,
            NettyContainerResponseContext responseContext,
            ResourceMethodInvoker invoker,
            MediaType mediaType,
            OutputStream out)
            throws IOException
    {
        Class<Object> entityClass = (Class<Object>) (declaredType != null ? declaredType : entity.getClass());
        Type genericType = declaredGenericType != null ? declaredGenericType : entityClass;
        Annotation[] annotations = declaredAnnotations != null ? declaredAnnotations : new Annotation[0];
        MediaType effectiveType = mediaType == null ? MediaType.APPLICATION_OCTET_STREAM_TYPE : mediaType;

        MessageBodyWriter<Object> specificWriter = providers.findSpecificMessageBodyWriter(entityClass, genericType, annotations, effectiveType);
        if (specificWriter != null) {
            specificWriter.writeTo(entity, entityClass, genericType, annotations, effectiveType, responseContext.getHeaders(), out);
            return;
        }
        MessageBodyWriter<Object> customWriter = providers.findMessageBodyWriter(entityClass, genericType, annotations, effectiveType);
        if (customWriter != null) {
            customWriter.writeTo(entity, entityClass, genericType, annotations, effectiveType, responseContext.getHeaders(), out);
            return;
        }
        if (writeBuiltInEntity(entity, out, effectiveType)) {
            return;
        }
        if (providers.hasBuiltInJsonMapper() && !responseContext.getHeaders().containsKey("X-Content-Type-Options")) {
            responseContext.getHeaders().putSingle("X-Content-Type-Options", "nosniff");
        }
        writeJsonEntity(providers, invoker, entity, out);
    }

    static boolean writeBuiltInEntity(Object entity, OutputStream out)
            throws IOException
    {
        return writeBuiltInEntity(entity, out, null);
    }

    static boolean writeBuiltInEntity(Object entity, OutputStream out, MediaType mediaType)
            throws IOException
    {
        if (entity instanceof StreamingOutput streamingOutput) {
            streamingOutput.write(out);
            return true;
        }
        if (entity instanceof ByteBufferListEntity bufferList) {
            for (ByteBuffer buffer : bufferList.buffers()) {
                writeByteBuffer(buffer, out);
            }
            return true;
        }
        if (entity instanceof ByteBuffer buffer) {
            writeByteBuffer(buffer, out);
            return true;
        }
        if (entity instanceof byte[] bytes) {
            out.write(bytes);
            return true;
        }
        if (entity instanceof String s) {
            out.write(s.getBytes(resolveCharset(mediaType)));
            return true;
        }
        if (entity instanceof InputStream in) {
            try (InputStream stream = in) {
                stream.transferTo(out);
            }
            return true;
        }
        return false;
    }

    private static Charset resolveCharset(MediaType mediaType)
    {
        if (mediaType != null) {
            String charsetName = mediaType.getParameters().get(MediaType.CHARSET_PARAMETER);
            if (charsetName != null && !charsetName.isEmpty()) {
                return Charset.forName(charsetName);
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static void writeByteBuffer(ByteBuffer buffer, OutputStream out)
            throws IOException
    {
        int remaining = buffer.remaining();
        if (remaining == 0) {
            return;
        }
        if (buffer.hasArray()) {
            out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), remaining);
            return;
        }
        ByteBuffer view = buffer.duplicate();
        byte[] chunk = new byte[Math.min(remaining, 8192)];
        while (view.hasRemaining()) {
            int toRead = Math.min(view.remaining(), chunk.length);
            view.get(chunk, 0, toRead);
            out.write(chunk, 0, toRead);
        }
    }

    static void writeJsonEntity(ProviderRegistry providers, ResourceMethodInvoker invoker, Object entity, OutputStream out)
    {
        ObjectWriter staticWriter = (invoker != null && invoker.getStaticJsonWriter() != null && invoker.getMethod().getReturnType().isInstance(entity))
                ? invoker.getStaticJsonWriter()
                : null;
        if (staticWriter != null) {
            staticWriter.writeValue(out, entity);
        }
        else {
            providers.getJsonMapper().writeValue(out, entity);
        }
    }
}
