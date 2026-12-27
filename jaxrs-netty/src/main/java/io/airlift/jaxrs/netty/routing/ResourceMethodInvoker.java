package io.airlift.jaxrs.netty.routing;

import io.airlift.jaxrs.NonBlocking;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.routing.ParameterExtractor.CompiledParameter;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.ext.WriterInterceptor;
import tools.jackson.databind.ObjectWriter;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

import static java.util.Objects.requireNonNull;

public final class ResourceMethodInvoker
{
    public record ProduceMatch(MediaType mediaType, double quality, int acceptSpecificity, int produceSpecificity)
            implements Comparable<ProduceMatch>
    {
        @Override
        public int compareTo(ProduceMatch other)
        {
            int cmp = Double.compare(other.quality, this.quality);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(other.acceptSpecificity, this.acceptSpecificity);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(other.produceSpecificity, this.produceSpecificity);
        }
    }

    private final Object resourceInstance;
    private final Method method;
    private final String httpMethod;
    private final PathTemplate pathTemplate;
    private final List<MediaType> consumes;
    private final List<MediaType> produces;
    private final MediaType defaultProduceMediaType;
    private final boolean nonBlocking;
    private final boolean managedAsync;
    private final boolean suspended;
    private final boolean completionStageReturn;
    private final boolean voidReturn;
    private final boolean requiresRequestContext;
    private final boolean requiresCancellation;
    private final boolean requiresHttpExchange;
    private final Annotation[] methodAnnotations;
    private final Type genericReturnType;
    private final ParameterExtractor[] extractors;
    private final MethodHandle zeroArgHandle;
    private final MethodHandle singleArgHandle;
    private final MethodHandle spreadHandle;
    private final ObjectWriter staticJsonWriter;
    private final ProviderRegistry.MethodProviders methodProviders;

    private ResourceMethodInvoker(
            Object resourceInstance,
            Method method,
            String httpMethod,
            PathTemplate pathTemplate,
            List<MediaType> consumes,
            List<MediaType> produces,
            boolean nonBlocking,
            boolean managedAsync,
            boolean suspended,
            boolean requiresRequestContext,
            boolean requiresCancellation,
            boolean requiresHttpExchange,
            ParameterExtractor[] extractors,
            MethodHandle zeroArgHandle,
            MethodHandle singleArgHandle,
            MethodHandle spreadHandle,
            ObjectWriter staticJsonWriter,
            ProviderRegistry.MethodProviders methodProviders)
    {
        this.resourceInstance = requireNonNull(resourceInstance, "resourceInstance is null");
        this.method = requireNonNull(method, "method is null");
        this.httpMethod = requireNonNull(httpMethod, "httpMethod is null");
        this.pathTemplate = requireNonNull(pathTemplate, "pathTemplate is null");
        this.consumes = List.copyOf(consumes);
        this.produces = List.copyOf(produces);
        this.defaultProduceMediaType = selectDefaultProduceMediaType(produces);
        this.nonBlocking = nonBlocking;
        this.managedAsync = managedAsync;
        this.suspended = suspended;
        this.completionStageReturn = CompletionStage.class.isAssignableFrom(method.getReturnType());
        this.voidReturn = method.getReturnType() == void.class;
        this.requiresRequestContext = requiresRequestContext;
        this.requiresCancellation = requiresCancellation;
        this.requiresHttpExchange = requiresHttpExchange;
        this.methodAnnotations = method.getAnnotations();
        this.genericReturnType = method.getGenericReturnType();
        this.extractors = extractors;
        this.zeroArgHandle = zeroArgHandle;
        this.singleArgHandle = singleArgHandle;
        this.spreadHandle = spreadHandle;
        this.staticJsonWriter = staticJsonWriter;
        this.methodProviders = methodProviders;
    }

    public static ResourceMethodInvoker compile(
            Object resourceInstance,
            Class<?> resourceClass,
            Method method,
            String httpMethod,
            PathTemplate pathTemplate,
            ProviderRegistry providers)
    {
        return compile(resourceInstance, resourceClass, method, method, httpMethod, pathTemplate, providers);
    }

    public static ResourceMethodInvoker compile(
            Object resourceInstance,
            Class<?> resourceClass,
            Method method,
            Method annotationSource,
            String httpMethod,
            PathTemplate pathTemplate,
            ProviderRegistry providers)
    {
        Method source = annotationSource != null ? annotationSource : method;
        List<MediaType> consumes = resolveMediaTypes(
                source.getAnnotation(Consumes.class),
                resourceClass.getAnnotation(Consumes.class),
                source.getDeclaringClass().getAnnotation(Consumes.class));
        List<MediaType> produces = resolveMediaTypes(
                source.getAnnotation(Produces.class),
                resourceClass.getAnnotation(Produces.class),
                source.getDeclaringClass().getAnnotation(Produces.class));
        boolean nonBlocking = source.isAnnotationPresent(NonBlocking.class)
                || method.isAnnotationPresent(NonBlocking.class)
                || resourceClass.isAnnotationPresent(NonBlocking.class);
        return compileInternal(resourceInstance, resourceClass, method, source, httpMethod, pathTemplate, consumes, produces, nonBlocking, false, providers);
    }

    public static ResourceMethodInvoker compile(
            Object resourceInstance,
            Class<?> resourceClass,
            Method method,
            String httpMethod,
            PathTemplate pathTemplate,
            List<MediaType> consumes,
            List<MediaType> produces,
            boolean nonBlocking,
            ProviderRegistry providers)
    {
        return compile(resourceInstance, resourceClass, method, httpMethod, pathTemplate, consumes, produces, nonBlocking, false, providers);
    }

    public static ResourceMethodInvoker compile(
            Object resourceInstance,
            Class<?> resourceClass,
            Method method,
            String httpMethod,
            PathTemplate pathTemplate,
            List<MediaType> consumes,
            List<MediaType> produces,
            boolean nonBlocking,
            boolean managedAsync,
            ProviderRegistry providers)
    {
        return compileInternal(resourceInstance, resourceClass, method, method, httpMethod, pathTemplate, consumes, produces, nonBlocking, managedAsync, providers);
    }

    private static ResourceMethodInvoker compileInternal(
            Object resourceInstance,
            Class<?> resourceClass,
            Method method,
            Method annotationSource,
            String httpMethod,
            PathTemplate pathTemplate,
            List<MediaType> consumes,
            List<MediaType> produces,
            boolean nonBlocking,
            boolean managedAsync,
            ProviderRegistry providers)
    {
        requireNonNull(resourceInstance, "resourceInstance is null");
        requireNonNull(method, "method is null");

        boolean classEncoded = resourceClass.isAnnotationPresent(Encoded.class)
                || method.isAnnotationPresent(Encoded.class)
                || annotationSource.isAnnotationPresent(Encoded.class)
                || annotationSource.getDeclaringClass().isAnnotationPresent(Encoded.class);

        ProviderRegistry.MethodProviders methodProviders = providers.resolveForMethod(resourceClass, annotationSource);

        Parameter[] parameters = method.getParameters();
        Parameter[] annotatedParameters = annotationSource.getParameters();
        ParameterExtractor[] extractors = new ParameterExtractor[parameters.length];
        boolean suspended = false;
        boolean requiresRequestContext = JaxrsContextRegistry.hasContextFields(resourceClass);
        boolean requiresCancellation = false;
        boolean requiresHttpExchange = false;
        int entityParamCount = 0;
        for (int i = 0; i < parameters.length; i++) {
            Parameter effectiveParam = parameters[i].getAnnotations().length > 0 ? parameters[i] : annotatedParameters[i];
            if (effectiveParam.isAnnotationPresent(Suspended.class)) {
                suspended = true;
            }
            CompiledParameter compiled = ParameterExtractor.compile(
                    parameters[i],
                    effectiveParam.getAnnotations(),
                    providers,
                    classEncoded);
            if (compiled.isEntity()) {
                entityParamCount++;
                if (entityParamCount > 1) {
                    throw new IllegalArgumentException("Resource method has multiple entity parameters: " + method);
                }
            }
            extractors[i] = compiled.extractor();
            requiresRequestContext |= compiled.requiresRequestContext();
            requiresCancellation |= compiled.requiresCancellation();
            requiresHttpExchange |= compiled.requiresHttpExchange();
        }

        MethodHandle zeroArgHandle = null;
        MethodHandle singleArgHandle = null;
        MethodHandle spreadHandle = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            MethodHandle raw;
            try {
                raw = lookup.unreflect(method);
            }
            catch (IllegalAccessException e) {
                method.setAccessible(true);
                raw = MethodHandles.lookup().unreflect(method);
            }
            MethodHandle bound = raw.bindTo(resourceInstance);
            boolean isVoid = bound.type().returnType() == void.class;
            if (parameters.length == 0) {
                zeroArgHandle = bound.asType(MethodType.methodType(isVoid ? void.class : Object.class));
            }
            else if (parameters.length == 1) {
                singleArgHandle = bound.asType(MethodType.methodType(isVoid ? void.class : Object.class, Object.class));
            }
            else {
                MethodHandle adapted = bound.asSpreader(Object[].class, parameters.length);
                spreadHandle = adapted.asType(MethodType.methodType(isVoid ? void.class : Object.class, Object[].class));
            }
        }
        catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to compile MethodHandle for " + method, e);
        }

        ObjectWriter staticJsonWriter = null;
        Class<?> returnType = method.getReturnType();
        if (returnType != void.class
                && returnType != Void.class
                && !Response.class.isAssignableFrom(returnType)
                && !CompletionStage.class.isAssignableFrom(returnType)
                && returnType != String.class
                && returnType != byte[].class
                && !StreamingOutput.class.isAssignableFrom(returnType)) {
            staticJsonWriter = providers.getJsonMapper().writerFor(
                    providers.getJsonMapper().getTypeFactory().constructType(method.getGenericReturnType()));
        }

        return new ResourceMethodInvoker(
                resourceInstance,
                method,
                httpMethod,
                pathTemplate,
                consumes,
                produces,
                nonBlocking,
                managedAsync,
                suspended,
                requiresRequestContext,
                requiresCancellation,
                requiresHttpExchange,
                extractors,
                zeroArgHandle,
                singleArgHandle,
                spreadHandle,
                staticJsonWriter,
                methodProviders);
    }

    public Object invoke(
            NettyContainerRequestContext requestContext,
            Map<String, String> pathParams,
            RequestCancellation cancellation,
            NettyAsyncResponse asyncResponse)
            throws Throwable
    {
        if (extractors.length == 0) {
            if (voidReturn) {
                zeroArgHandle.invokeExact();
                return null;
            }
            return zeroArgHandle.invokeExact();
        }
        if (extractors.length == 1) {
            Object arg0 = extractors[0].extract(requestContext, pathParams, cancellation, asyncResponse);
            if (voidReturn) {
                singleArgHandle.invokeExact(arg0);
                return null;
            }
            return singleArgHandle.invokeExact(arg0);
        }
        Object[] args = new Object[extractors.length];
        for (int i = 0; i < extractors.length; i++) {
            args[i] = extractors[i].extract(requestContext, pathParams, cancellation, asyncResponse);
        }
        if (voidReturn) {
            spreadHandle.invokeExact(args);
            return null;
        }
        return spreadHandle.invokeExact(args);
    }

    public Object getResourceInstance()
    {
        return resourceInstance;
    }

    public Method getMethod()
    {
        return method;
    }

    public String getHttpMethod()
    {
        return httpMethod;
    }

    public PathTemplate getPathTemplate()
    {
        return pathTemplate;
    }

    public List<MediaType> getConsumes()
    {
        return consumes;
    }

    public List<MediaType> getProduces()
    {
        return produces;
    }

    public MediaType getDefaultProduceMediaType()
    {
        return defaultProduceMediaType;
    }

    public boolean isNonBlocking()
    {
        return nonBlocking;
    }

    public boolean isManagedAsync()
    {
        return managedAsync;
    }

    public boolean isSuspended()
    {
        return suspended;
    }

    public boolean isCompletionStageReturn()
    {
        return completionStageReturn;
    }

    public boolean requiresRequestContext()
    {
        return requiresRequestContext;
    }

    public boolean requiresCancellation()
    {
        return requiresCancellation;
    }

    public boolean requiresHttpExchange()
    {
        return requiresHttpExchange;
    }

    public Annotation[] getMethodAnnotations()
    {
        return methodAnnotations;
    }

    public Type getGenericReturnType()
    {
        return genericReturnType;
    }

    public ObjectWriter getStaticJsonWriter()
    {
        return staticJsonWriter;
    }

    public List<ContainerRequestFilter> getRequestFilters()
    {
        return methodProviders.requestFilters();
    }

    public List<ContainerResponseFilter> getResponseFilters()
    {
        return methodProviders.responseFilters();
    }

    public List<WriterInterceptor> getWriterInterceptors()
    {
        return methodProviders.writerInterceptors();
    }

    public boolean hasMethodProviders()
    {
        return !methodProviders.isEmpty();
    }

    public boolean consumesCompatible(MediaType contentType)
    {
        return consumesCompatible(contentType, false);
    }

    public boolean consumesCompatible(MediaType contentType, boolean hasEntity)
    {
        if (consumes.isEmpty()) {
            return true;
        }
        MediaType effective = contentType;
        if (effective == null) {
            if (!hasEntity) {
                return true;
            }
            effective = MediaType.APPLICATION_OCTET_STREAM_TYPE;
        }
        for (MediaType candidate : consumes) {
            if (candidate.isCompatible(effective)) {
                return true;
            }
        }
        return false;
    }

    public ProduceMatch negotiateProduceMatch(List<MediaType> acceptable)
    {
        List<MediaType> effectiveProduces = produces.isEmpty() ? List.of(MediaType.WILDCARD_TYPE) : produces;
        ProduceMatch best = null;
        for (MediaType produce : effectiveProduces) {
            // Find the most specific matching Accept range for this produced type so a specific q=0 overrides a broader wildcard
            MediaType bestAccept = null;
            int bestAcceptSpec = -1;
            int bestAcceptParamCount = -1;
            double bestAcceptQ = -1.0;

            for (MediaType accept : acceptable) {
                if (accept.isCompatible(produce) && mediaParametersMatch(accept, produce)) {
                    int spec = mediaTypeSpecificity(accept);
                    String qStr = accept.getParameters().get("q");
                    double q = parseQuality(qStr);
                    int paramCount = accept.getParameters().size() - (qStr != null ? 1 : 0);
                    if (spec > bestAcceptSpec
                            || (spec == bestAcceptSpec && paramCount > bestAcceptParamCount)
                            || (spec == bestAcceptSpec && paramCount == bestAcceptParamCount && q > bestAcceptQ)) {
                        bestAccept = accept;
                        bestAcceptSpec = spec;
                        bestAcceptParamCount = paramCount;
                        bestAcceptQ = q;
                    }
                }
            }
            if (bestAccept == null || bestAcceptQ <= 0.0) {
                continue;
            }
            MediaType resolved;
            if (produces.isEmpty()) {
                resolved = MediaType.WILDCARD_TYPE;
            }
            else if (!produce.isWildcardType() && !produce.isWildcardSubtype()) {
                resolved = produce;
            }
            else if (!bestAccept.isWildcardType() && !bestAccept.isWildcardSubtype()) {
                resolved = stripQualityParam(bestAccept);
            }
            else {
                resolved = mediaTypeSpecificity(produce) >= mediaTypeSpecificity(bestAccept)
                        ? produce
                        : stripQualityParam(bestAccept);
            }
            ProduceMatch candidate = new ProduceMatch(resolved, bestAcceptQ, bestAcceptSpec, mediaTypeSpecificity(produce));
            if (best == null || candidate.compareTo(best) < 0) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean mediaParametersMatch(MediaType accept, MediaType produce)
    {
        Map<String, String> acceptParams = accept.getParameters();
        if (acceptParams.isEmpty()) {
            return true;
        }
        Map<String, String> produceParams = produce.getParameters();
        for (Map.Entry<String, String> entry : acceptParams.entrySet()) {
            String key = entry.getKey();
            if ("q".equalsIgnoreCase(key)) {
                continue;
            }
            String producedValue = produceParams.get(key);
            if (producedValue == null) {
                continue;
            }
            if ("charset".equalsIgnoreCase(key)
                    ? !entry.getValue().equalsIgnoreCase(producedValue)
                    : !entry.getValue().equals(producedValue)) {
                return false;
            }
        }
        return true;
    }

    private static int mediaTypeSpecificity(MediaType mt)
    {
        return (mt.isWildcardType() ? 0 : 2) + (mt.isWildcardSubtype() ? 0 : 1);
    }

    private static double parseQuality(String qParam)
    {
        if (qParam == null || qParam.isEmpty()) {
            return 1.0;
        }
        try {
            return Double.parseDouble(qParam);
        }
        catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    private static MediaType stripQualityParam(MediaType mt)
    {
        if (!mt.getParameters().containsKey("q")) {
            return mt;
        }
        Map<String, String> params = new LinkedHashMap<>(mt.getParameters());
        params.remove("q");
        return new MediaType(mt.getType(), mt.getSubtype(), params);
    }

    private static MediaType selectDefaultProduceMediaType(List<MediaType> produces)
    {
        for (MediaType mediaType : produces) {
            if (!mediaType.isWildcardType() && !mediaType.isWildcardSubtype()) {
                return mediaType;
            }
        }
        return produces.isEmpty() ? MediaType.WILDCARD_TYPE : produces.getFirst();
    }

    private static List<MediaType> resolveMediaTypes(Consumes methodAnn, Consumes classAnn, Consumes declaringClassAnn)
    {
        String[] raw = methodAnn != null
                ? methodAnn.value()
                : (classAnn != null ? classAnn.value() : (declaringClassAnn != null ? declaringClassAnn.value() : null));
        return parseMediaTypeList(raw);
    }

    private static List<MediaType> resolveMediaTypes(Produces methodAnn, Produces classAnn, Produces declaringClassAnn)
    {
        String[] raw = methodAnn != null
                ? methodAnn.value()
                : (classAnn != null ? classAnn.value() : (declaringClassAnn != null ? declaringClassAnn.value() : null));
        return parseMediaTypeList(raw);
    }

    private static List<MediaType> parseMediaTypeList(String[] raw)
    {
        if (raw == null || raw.length == 0) {
            return List.of();
        }
        List<MediaType> list = new ArrayList<>(raw.length);
        for (String entry : raw) {
            for (String token : HeaderUtil.splitOutsideQuotes(entry, ',')) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    list.add(MediaType.valueOf(trimmed));
                }
            }
        }
        return list;
    }
}
