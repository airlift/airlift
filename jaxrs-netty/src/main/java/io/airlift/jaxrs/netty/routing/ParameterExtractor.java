package io.airlift.jaxrs.netty.routing;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.jaxrs.CustomParameterProvider;
import io.airlift.jaxrs.RemoteAddress;
import io.airlift.jaxrs.RemoteAddressFeature;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufUtil;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.NotSupportedException;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.MessageBodyReader;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

@FunctionalInterface
public interface ParameterExtractor
{
    record CompiledParameter(
            ParameterExtractor extractor,
            boolean requiresRequestContext,
            boolean requiresCancellation,
            boolean requiresHttpExchange,
            boolean isEntity) {}

    Object extract(
            NettyContainerRequestContext requestContext,
            Map<String, String> pathParams,
            RequestCancellation cancellation,
            NettyAsyncResponse asyncResponse)
            throws IOException;

    enum ParamSource
    {
        PATH,
        QUERY,
        HEADER,
        COOKIE,
        FORM,
    }

    @FunctionalInterface
    interface ValueListSupplier
    {
        List<String> get(NettyContainerRequestContext ctx)
                throws IOException;
    }

    static CompiledParameter compile(Parameter parameter, ProviderRegistry providers, boolean classEncoded)
    {
        return compile(parameter, parameter.getAnnotations(), providers, classEncoded);
    }

    static CompiledParameter compile(
            Parameter parameter,
            Annotation[] effectiveAnnotations,
            ProviderRegistry providers,
            boolean classEncoded)
    {
        return compileAnnotated(
                parameter.getType(),
                parameter.getParameterizedType(),
                effectiveAnnotations,
                parameter,
                providers,
                classEncoded,
                true,
                new LinkedHashSet<>());
    }

    private static CompiledParameter compileAnnotated(
            Class<?> rawType,
            Type genericType,
            Annotation[] annotations,
            Parameter parameter,
            ProviderRegistry providers,
            boolean classEncoded,
            boolean allowEntity,
            Set<Class<?>> activeBeanTypes)
    {
        boolean encoded = classEncoded || hasAnnotation(annotations, Encoded.class);

        DefaultValue defaultAnnotation = findAnnotation(annotations, DefaultValue.class);
        String defaultValue = defaultAnnotation == null ? null : defaultAnnotation.value();

        if (hasAnnotation(annotations, Suspended.class)) {
            if (!allowEntity) {
                return null;
            }
            if (!AsyncResponse.class.isAssignableFrom(rawType)) {
                throw new IllegalArgumentException("@Suspended parameter must be AsyncResponse: " + parameter);
            }
            return new CompiledParameter((_, _, _, asyncResponse) -> asyncResponse, false, false, false, false);
        }

        if (hasAnnotation(annotations, BeanParam.class)) {
            return compileBeanParam(rawType, providers, encoded, activeBeanTypes);
        }

        if (hasAnnotation(annotations, MatrixParam.class)) {
            throw new IllegalArgumentException("Unsupported JAX-RS parameter annotation @MatrixParam on " + rawType.getName());
        }

        if (hasAnnotation(annotations, Context.class)) {
            if (UriInfo.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getUriInfo(), true, false, false, false);
            }
            if (HttpHeaders.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getNettyHttpHeaders(), true, false, false, false);
            }
            if (SecurityContext.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getSecurityContext(), true, false, false, false);
            }
            if (ContainerRequestContext.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx, true, false, false, false);
            }
            if (Request.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx, true, false, false, false);
            }
            if (RequestCancellation.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((_, _, cancellation, _) -> cancellation, false, true, false, false);
            }
            if (HttpRequest.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getHttpRequest(), true, false, true, false);
            }
            if (HttpResponse.class.isAssignableFrom(rawType)) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getHttpResponse(), true, false, true, false);
            }
            if (RemoteAddress.class.equals(rawType)) {
                return new CompiledParameter(
                        (ctx, _, _, _) -> ctx.getProperty(RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE) instanceof RemoteAddress remoteAddress
                                ? remoteAddress
                                : RemoteAddress.empty(),
                        true,
                        false,
                        false,
                        false);
            }
            if (parameter != null) {
                for (CustomParameterProvider provider : providers.getCustomParameterProviders()) {
                    Optional<CustomParameterProvider.CustomParameterExtractor> custom = provider.resolve(parameter);
                    if (custom.isPresent()) {
                        CustomParameterProvider.CustomParameterExtractor extractor = custom.orElseThrow();
                        return new CompiledParameter((ctx, _, _, _) -> extractor.extract(ctx), true, false, false, false);
                    }
                }
            }
            throw new IllegalArgumentException("Unsupported @Context type: " + rawType.getName());
        }

        if (parameter != null) {
            for (CustomParameterProvider provider : providers.getCustomParameterProviders()) {
                Optional<CustomParameterProvider.CustomParameterExtractor> custom = provider.resolve(parameter);
                if (custom.isPresent()) {
                    CustomParameterProvider.CustomParameterExtractor extractor = custom.orElseThrow();
                    return new CompiledParameter((ctx, _, _, _) -> extractor.extract(ctx), true, false, false, false);
                }
            }
        }

        PathParam pathParam = findAnnotation(annotations, PathParam.class);
        if (pathParam != null) {
            String name = pathParam.value();
            Function<String, Object> converter = compileConverter(rawType, genericType);
            ParameterExtractor extractor = (_, pathParams, _, _) -> {
                String val = pathParams.get(name);
                if (val == null) {
                    val = defaultValue;
                }
                else if (!encoded && val.indexOf('%') >= 0) {
                    try {
                        val = URLDecoder.decode(val.replace("+", "%2B"), StandardCharsets.UTF_8);
                    }
                    catch (IllegalArgumentException e) {
                        throw new BadRequestException("Invalid percent-encoding in path parameter: " + name, e);
                    }
                }
                return convertSingle(val, rawType, converter, ParamSource.PATH);
            };
            return new CompiledParameter(extractor, false, false, false, false);
        }

        QueryParam queryParam = findAnnotation(annotations, QueryParam.class);
        if (queryParam != null) {
            String name = queryParam.value();
            return new CompiledParameter(
                    compileMultiValueExtractor(
                            rawType,
                            genericType,
                            defaultValue,
                            ParamSource.QUERY,
                            ctx -> ctx.getUriInfo().getQueryParameters(!encoded).get(name)),
                    true,
                    false,
                    false,
                    false);
        }

        HeaderParam headerParam = findAnnotation(annotations, HeaderParam.class);
        if (headerParam != null) {
            String name = headerParam.value();
            return new CompiledParameter(
                    compileMultiValueExtractor(
                            rawType,
                            genericType,
                            defaultValue,
                            ParamSource.HEADER,
                            ctx -> ctx.getNettyHttpHeaders().getRequestHeader(name)),
                    true,
                    false,
                    false,
                    false);
        }

        CookieParam cookieParam = findAnnotation(annotations, CookieParam.class);
        if (cookieParam != null) {
            String name = cookieParam.value();
            if (rawType == Cookie.class) {
                return new CompiledParameter((ctx, _, _, _) -> ctx.getCookies().get(name), true, false, false, false);
            }
            Function<String, Object> converter = compileConverter(rawType, genericType);
            return new CompiledParameter((ctx, _, _, _) -> {
                Cookie cookie = ctx.getCookies().get(name);
                String val = cookie == null ? defaultValue : cookie.getValue();
                return convertSingle(val, rawType, converter, ParamSource.COOKIE);
            }, true, false, false, false);
        }

        FormParam formParam = findAnnotation(annotations, FormParam.class);
        if (formParam != null) {
            String name = formParam.value();
            return new CompiledParameter(
                    compileMultiValueExtractor(
                            rawType,
                            genericType,
                            defaultValue,
                            ParamSource.FORM,
                            ctx -> ctx.getFormParams(!encoded).getOrDefault(name, List.of())),
                    true,
                    false,
                    false,
                    false);
        }

        if (!allowEntity) {
            return null;
        }

        // Entity parameter
        return new CompiledParameter(
                compileEntityExtractor(rawType, genericType, annotations, providers),
                true,
                false,
                false,
                true);
    }

    private static CompiledParameter compileBeanParam(
            Class<?> beanClass,
            ProviderRegistry providers,
            boolean parentEncoded,
            Set<Class<?>> activeBeanTypes)
    {
        if (!activeBeanTypes.add(beanClass)) {
            throw new IllegalArgumentException("Cyclic @BeanParam reference: " + beanClass.getName());
        }
        try {
            boolean beanEncoded = parentEncoded || beanClass.isAnnotationPresent(Encoded.class);

            Constructor<?> selectedCtor = null;
            List<CompiledParameter> selectedCtorParams = null;
            for (Constructor<?> ctor : beanClass.getConstructors()) {
                Parameter[] ctorParams = ctor.getParameters();
                if (selectedCtor != null && ctorParams.length < selectedCtor.getParameterCount()) {
                    continue;
                }
                List<CompiledParameter> compiledParams = new ArrayList<>(ctorParams.length);
                boolean allInjectable = true;
                for (Parameter ctorParam : ctorParams) {
                    CompiledParameter compiled = compileAnnotated(
                            ctorParam.getType(),
                            ctorParam.getParameterizedType(),
                            ctorParam.getAnnotations(),
                            ctorParam,
                            providers,
                            beanEncoded,
                            false,
                            activeBeanTypes);
                    if (compiled == null) {
                        allInjectable = false;
                        break;
                    }
                    compiledParams.add(compiled);
                }
                if (allInjectable && (selectedCtor == null || ctorParams.length > selectedCtor.getParameterCount())) {
                    selectedCtor = ctor;
                    selectedCtorParams = compiledParams;
                }
            }

            if (selectedCtor == null) {
                throw new IllegalArgumentException("No injectable public constructor found for @BeanParam type: " + beanClass.getName());
            }

            MethodHandle ctorHandle;
            try {
                MethodHandle raw;
                try {
                    raw = MethodHandles.publicLookup().unreflectConstructor(selectedCtor);
                }
                catch (IllegalAccessException e) {
                    selectedCtor.setAccessible(true);
                    raw = MethodHandles.lookup().unreflectConstructor(selectedCtor);
                }
                int paramCount = selectedCtor.getParameterCount();
                if (paramCount == 0) {
                    ctorHandle = raw.asType(MethodType.methodType(Object.class));
                }
                else {
                    ctorHandle = raw.asSpreader(Object[].class, paramCount)
                            .asType(MethodType.methodType(Object.class, Object[].class));
                }
            }
            catch (IllegalAccessException e) {
                throw new IllegalStateException("Failed to compile @BeanParam constructor for " + beanClass.getName(), e);
            }

            boolean requiresRequestContext = false;
            boolean requiresCancellation = false;
            boolean requiresHttpExchange = false;

            ParameterExtractor[] ctorExtractors = new ParameterExtractor[selectedCtorParams.size()];
            for (int i = 0; i < selectedCtorParams.size(); i++) {
                CompiledParameter cp = selectedCtorParams.get(i);
                ctorExtractors[i] = cp.extractor();
                requiresRequestContext |= cp.requiresRequestContext();
                requiresCancellation |= cp.requiresCancellation();
                requiresHttpExchange |= cp.requiresHttpExchange();
            }

            record FieldInjector(Field field, ParameterExtractor extractor) {}

            record SetterInjector(Method method, ParameterExtractor extractor) {}

            List<FieldInjector> fieldInjectors = new ArrayList<>();
            List<SetterInjector> setterInjectors = new ArrayList<>();
            for (Class<?> current = beanClass; current != null && current != Object.class; current = current.getSuperclass()) {
                if (!beanClass.isRecord()) {
                    for (Field field : current.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        CompiledParameter compiled = compileAnnotated(
                                field.getType(),
                                field.getGenericType(),
                                field.getAnnotations(),
                                null,
                                providers,
                                beanEncoded,
                                false,
                                activeBeanTypes);
                        if (compiled != null) {
                            field.setAccessible(true);
                            fieldInjectors.add(new FieldInjector(field, compiled.extractor()));
                            requiresRequestContext |= compiled.requiresRequestContext();
                            requiresCancellation |= compiled.requiresCancellation();
                            requiresHttpExchange |= compiled.requiresHttpExchange();
                        }
                    }
                }
                for (Method method : current.getDeclaredMethods()) {
                    if (Modifier.isStatic(method.getModifiers())
                            || method.isSynthetic()
                            || method.isBridge()
                            || method.getParameterCount() != 1) {
                        continue;
                    }
                    Parameter param = method.getParameters()[0];
                    Annotation[] merged = mergeAnnotations(method.getAnnotations(), param.getAnnotations());
                    if (!hasInjectionAnnotation(merged)) {
                        continue;
                    }
                    CompiledParameter compiled = compileAnnotated(
                            param.getType(),
                            param.getParameterizedType(),
                            merged,
                            param,
                            providers,
                            beanEncoded,
                            false,
                            activeBeanTypes);
                    if (compiled != null) {
                        method.setAccessible(true);
                        setterInjectors.add(new SetterInjector(method, compiled.extractor()));
                        requiresRequestContext |= compiled.requiresRequestContext();
                        requiresCancellation |= compiled.requiresCancellation();
                        requiresHttpExchange |= compiled.requiresHttpExchange();
                    }
                }
            }

            List<FieldInjector> fields = List.copyOf(fieldInjectors);
            List<SetterInjector> setters = List.copyOf(setterInjectors);
            ParameterExtractor extractor = (ctx, pathParams, cancellation, asyncResponse) -> {
                Object instance;
                try {
                    if (ctorExtractors.length == 0) {
                        instance = ctorHandle.invokeExact();
                    }
                    else {
                        Object[] args = new Object[ctorExtractors.length];
                        for (int i = 0; i < ctorExtractors.length; i++) {
                            args[i] = ctorExtractors[i].extract(ctx, pathParams, cancellation, asyncResponse);
                        }
                        instance = ctorHandle.invokeExact(args);
                    }
                }
                catch (RuntimeException | Error | IOException e) {
                    throw e;
                }
                catch (Throwable t) {
                    throw new IllegalStateException("Failed to instantiate @BeanParam " + beanClass.getName(), t);
                }

                for (FieldInjector fieldInjector : fields) {
                    Object value = fieldInjector.extractor().extract(ctx, pathParams, cancellation, asyncResponse);
                    try {
                        fieldInjector.field().set(instance, value);
                    }
                    catch (IllegalAccessException e) {
                        throw new IllegalStateException("Failed to inject @BeanParam field " + fieldInjector.field(), e);
                    }
                }
                for (SetterInjector setterInjector : setters) {
                    Object value = setterInjector.extractor().extract(ctx, pathParams, cancellation, asyncResponse);
                    try {
                        setterInjector.method().invoke(instance, value);
                    }
                    catch (IllegalAccessException e) {
                        throw new IllegalStateException("Failed to inject @BeanParam setter " + setterInjector.method(), e);
                    }
                    catch (InvocationTargetException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof RuntimeException re) {
                            throw re;
                        }
                        if (cause instanceof Error err) {
                            throw err;
                        }
                        if (cause instanceof IOException ioe) {
                            throw ioe;
                        }
                        throw new IllegalStateException("Failed to invoke @BeanParam setter " + setterInjector.method(), cause);
                    }
                }
                return instance;
            };

            return new CompiledParameter(extractor, requiresRequestContext, requiresCancellation, requiresHttpExchange, false);
        }
        finally {
            activeBeanTypes.remove(beanClass);
        }
    }

    private static <A extends Annotation> A findAnnotation(Annotation[] annotations, Class<A> annotationClass)
    {
        for (Annotation annotation : annotations) {
            if (annotationClass.isInstance(annotation)) {
                return annotationClass.cast(annotation);
            }
        }
        return null;
    }

    private static boolean hasAnnotation(Annotation[] annotations, Class<? extends Annotation> annotationClass)
    {
        return findAnnotation(annotations, annotationClass) != null;
    }

    private static boolean hasInjectionAnnotation(Annotation[] annotations)
    {
        for (Annotation annotation : annotations) {
            Class<? extends Annotation> type = annotation.annotationType();
            if (type == Context.class
                    || type == PathParam.class
                    || type == QueryParam.class
                    || type == HeaderParam.class
                    || type == CookieParam.class
                    || type == FormParam.class
                    || type == BeanParam.class
                    || type == MatrixParam.class) {
                return true;
            }
        }
        return false;
    }

    private static Annotation[] mergeAnnotations(Annotation[] first, Annotation[] second)
    {
        if (first.length == 0) {
            return second;
        }
        if (second.length == 0) {
            return first;
        }
        Annotation[] merged = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, merged, first.length, second.length);
        return merged;
    }

    private static ParameterExtractor compileMultiValueExtractor(
            Class<?> rawType,
            Type genericType,
            String defaultValue,
            ParamSource sourceType,
            ValueListSupplier source)
    {
        if (rawType == List.class || rawType == Set.class || rawType == SortedSet.class) {
            Class<?> elementClass = extractTypeArgument(genericType);
            Function<String, Object> elemConverter = compileConverter(elementClass, elementClass);
            boolean isSortedSet = (rawType == SortedSet.class);
            boolean isSet = (rawType == Set.class);
            return (ctx, _, _, _) -> {
                List<String> rawValues = source.get(ctx);
                if (rawValues == null || rawValues.isEmpty()) {
                    if (defaultValue != null) {
                        Object converted = convertElement(defaultValue, elemConverter, sourceType);
                        if (isSortedSet) {
                            SortedSet<Object> sorted = new TreeSet<>();
                            sorted.add(converted);
                            return Collections.unmodifiableSortedSet(sorted);
                        }
                        return isSet ? Set.of(converted) : List.of(converted);
                    }
                    if (isSortedSet) {
                        return Collections.emptySortedSet();
                    }
                    return isSet ? Set.of() : List.of();
                }
                if (isSortedSet) {
                    SortedSet<Object> sorted = new TreeSet<>();
                    for (String raw : rawValues) {
                        sorted.add(convertElement(raw, elemConverter, sourceType));
                    }
                    return Collections.unmodifiableSortedSet(sorted);
                }
                if (isSet) {
                    Set<Object> set = new LinkedHashSet<>(rawValues.size());
                    for (String raw : rawValues) {
                        set.add(convertElement(raw, elemConverter, sourceType));
                    }
                    return set;
                }
                List<Object> list = new ArrayList<>(rawValues.size());
                for (String raw : rawValues) {
                    list.add(convertElement(raw, elemConverter, sourceType));
                }
                return list;
            };
        }

        if (rawType == Optional.class) {
            Class<?> elementClass = extractTypeArgument(genericType);
            Function<String, Object> elemConverter = compileConverter(elementClass, elementClass);
            return (ctx, _, _, _) -> {
                List<String> rawValues = source.get(ctx);
                String first = (rawValues == null || rawValues.isEmpty()) ? defaultValue : rawValues.getFirst();
                return first == null ? Optional.empty() : Optional.of(convertElement(first, elemConverter, sourceType));
            };
        }

        Function<String, Object> converter = compileConverter(rawType, genericType);
        return (ctx, _, _, _) -> {
            List<String> rawValues = source.get(ctx);
            String first = (rawValues == null || rawValues.isEmpty()) ? defaultValue : rawValues.getFirst();
            return convertSingle(first, rawType, converter, sourceType);
        };
    }

    private static ParameterExtractor compileEntityExtractor(
            Class<?> rawType,
            Type genericType,
            Annotation[] annotations,
            ProviderRegistry providers)
    {
        JavaType jacksonType = providers.getJsonMapper().getTypeFactory().constructType(genericType);
        ObjectReader objectReader = providers.getJsonMapper().readerFor(jacksonType);

        return (ctx, _, _, _) -> {
            MediaType rawMediaType = ctx.getMediaType();
            MediaType mediaType = rawMediaType == null ? MediaType.APPLICATION_OCTET_STREAM_TYPE : rawMediaType;

            if (ctx.isEntityStreamReplaced()) {
                return readEntityFromStream(
                        rawType, genericType, annotations, mediaType, rawMediaType, ctx.getHeaders(), ctx.getEntityStream(), null, providers, objectReader);
            }

            return readEntityFromStream(
                    rawType, genericType, annotations, mediaType, rawMediaType, ctx.getHeaders(), ctx.getEntityStream(), ctx.getBody(), providers, objectReader);
        };
    }

    @SuppressWarnings("unchecked")
    private static Object readEntityFromStream(
            Class<?> rawType,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType,
            MediaType rawMediaType,
            jakarta.ws.rs.core.MultivaluedMap<String, String> headers,
            InputStream entityStream,
            ByteBuf rawBody,
            ProviderRegistry providers,
            ObjectReader objectReader)
            throws IOException
    {
        MessageBodyReader<Object> specificReader = providers.findSpecificMessageBodyReader(
                (Class<Object>) rawType, genericType, annotations, mediaType);
        if (specificReader != null) {
            return specificReader.readFrom(
                    (Class<Object>) rawType,
                    genericType,
                    annotations,
                    mediaType,
                    headers,
                    entityStream);
        }

        if (rawType == String.class) {
            Charset charset = resolveCharset(rawMediaType != null ? rawMediaType : mediaType);
            if (rawBody != null) {
                return rawBody.toString(charset);
            }
            return new String(entityStream.readAllBytes(), charset);
        }
        if (rawType == byte[].class) {
            if (rawBody != null) {
                return ByteBufUtil.getBytes(rawBody);
            }
            return entityStream.readAllBytes();
        }
        if (rawType == InputStream.class) {
            return entityStream;
        }
        if (rawType == Reader.class) {
            return new InputStreamReader(entityStream, resolveCharset(rawMediaType != null ? rawMediaType : mediaType));
        }

        MessageBodyReader<Object> customReader = providers.findMessageBodyReader(
                (Class<Object>) rawType, genericType, annotations, mediaType);
        if (customReader != null) {
            return customReader.readFrom(
                    (Class<Object>) rawType,
                    genericType,
                    annotations,
                    mediaType,
                    headers,
                    entityStream);
        }

        if (rawBody != null && !rawBody.isReadable()) {
            return null;
        }
        if (rawMediaType != null && !isJsonMediaType(rawMediaType)) {
            throw new NotSupportedException("Unsupported media type: " + rawMediaType);
        }
        try {
            if (rawBody != null) {
                try (InputStream in = new ByteBufInputStream(rawBody, false)) {
                    return objectReader.readValue(in);
                }
            }
            byte[] bytes = entityStream.readAllBytes();
            if (bytes.length == 0) {
                return null;
            }
            return objectReader.readValue(bytes);
        }
        catch (JacksonException e) {
            throw new BadRequestException("Invalid JSON payload: " + e.getOriginalMessage(), e);
        }
    }

    private static Charset resolveCharset(MediaType mediaType)
    {
        if (mediaType != null) {
            String charsetName = mediaType.getParameters().get(MediaType.CHARSET_PARAMETER);
            if (charsetName != null && !charsetName.isEmpty()) {
                try {
                    return Charset.forName(charsetName);
                }
                catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
                    throw new BadRequestException("Unsupported charset: " + charsetName, e);
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static boolean isJsonMediaType(MediaType mediaType)
    {
        if (mediaType.isWildcardType() || mediaType.isWildcardSubtype()) {
            return true;
        }
        String type = mediaType.getType().toLowerCase(Locale.ROOT);
        String subtype = mediaType.getSubtype().toLowerCase(Locale.ROOT);
        return (type.equals("application") && (subtype.equals("json") || subtype.endsWith("+json")))
                || (type.equals("text") && subtype.equals("json"));
    }

    private static Object convertSingle(String value, Class<?> rawType, Function<String, Object> converter, ParamSource source)
    {
        if (value == null) {
            if (rawType.isPrimitive()) {
                return defaultPrimitive(rawType);
            }
            return null;
        }
        return convertElement(value, converter, source);
    }

    private static Object convertElement(String value, Function<String, Object> converter, ParamSource source)
    {
        try {
            return converter.apply(value);
        }
        catch (RuntimeException e) {
            if (source == ParamSource.PATH || source == ParamSource.QUERY) {
                throw new NotFoundException(e);
            }
            throw new BadRequestException("Invalid parameter value: " + value, e);
        }
    }

    private static Object defaultPrimitive(Class<?> primitive)
    {
        if (primitive == int.class) {
            return 0;
        }
        if (primitive == long.class) {
            return 0L;
        }
        if (primitive == boolean.class) {
            return false;
        }
        if (primitive == double.class) {
            return 0.0d;
        }
        if (primitive == float.class) {
            return 0.0f;
        }
        if (primitive == short.class) {
            return (short) 0;
        }
        if (primitive == byte.class) {
            return (byte) 0;
        }
        if (primitive == char.class) {
            return '\0';
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Function<String, Object> compileConverter(Class<?> rawType, Type genericType)
    {
        if (rawType == String.class) {
            return s -> s;
        }
        if (rawType == int.class || rawType == Integer.class) {
            return Integer::valueOf;
        }
        if (rawType == long.class || rawType == Long.class) {
            return Long::valueOf;
        }
        if (rawType == boolean.class || rawType == Boolean.class) {
            return Boolean::valueOf;
        }
        if (rawType == double.class || rawType == Double.class) {
            return Double::valueOf;
        }
        if (rawType == float.class || rawType == Float.class) {
            return Float::valueOf;
        }
        if (rawType == short.class || rawType == Short.class) {
            return Short::valueOf;
        }
        if (rawType == byte.class || rawType == Byte.class) {
            return Byte::valueOf;
        }
        if (rawType == UUID.class) {
            return UUID::fromString;
        }

        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        if (rawType.isEnum()) {
            try {
                Method fromString = rawType.getMethod("fromString", String.class);
                if (Modifier.isStatic(fromString.getModifiers()) && rawType.isAssignableFrom(fromString.getReturnType())) {
                    MethodHandle mh = lookup.unreflect(fromString);
                    return s -> invokeStaticFactory(mh, s);
                }
            }
            catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
            Class<? extends Enum> enumType = (Class<? extends Enum>) rawType;
            return s -> Enum.valueOf(enumType, s);
        }

        for (String factoryName : List.of("valueOf", "fromString")) {
            try {
                Method m = rawType.getMethod(factoryName, String.class);
                if (Modifier.isStatic(m.getModifiers()) && rawType.isAssignableFrom(m.getReturnType())) {
                    MethodHandle mh = lookup.unreflect(m);
                    return s -> invokeStaticFactory(mh, s);
                }
            }
            catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        try {
            Constructor<?> ctor = rawType.getConstructor(String.class);
            MethodHandle mh = lookup.unreflectConstructor(ctor);
            return s -> invokeStaticFactory(mh, s);
        }
        catch (NoSuchMethodException | IllegalAccessException ignored) {
        }

        throw new IllegalArgumentException("Unsupported JAX-RS parameter type: " + genericType);
    }

    private static Object invokeStaticFactory(MethodHandle mh, String s)
    {
        try {
            return mh.invoke(s);
        }
        catch (RuntimeException | Error e) {
            throw e;
        }
        catch (Throwable t) {
            throw new IllegalArgumentException("Failed to convert parameter value: " + s, t);
        }
    }

    private static Class<?> extractTypeArgument(Type genericType)
    {
        if (genericType instanceof ParameterizedType pt) {
            Type arg = pt.getActualTypeArguments()[0];
            if (arg instanceof Class<?> clazz) {
                return clazz;
            }
        }
        return String.class;
    }
}
