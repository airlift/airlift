package io.airlift.jaxrs.netty.routing;

import io.airlift.jaxrs.CustomParameterProvider;
import io.airlift.jaxrs.JaxRsJsonMapper;
import io.airlift.jaxrs.ManagedAsyncExecutorProvider;
import io.airlift.jaxrs.netty.routing.SimpleFeatureContext.RegisteredComponent;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.WriterInterceptor;
import tools.jackson.databind.json.JsonMapper;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import static java.util.Objects.requireNonNull;

public final class ProviderRegistry
{
    public record MethodProviders(
            List<ContainerRequestFilter> requestFilters,
            List<ContainerResponseFilter> responseFilters,
            List<WriterInterceptor> writerInterceptors)
    {
        public boolean isEmpty()
        {
            return requestFilters.isEmpty()
                    && responseFilters.isEmpty()
                    && writerInterceptors.isEmpty();
        }
    }

    private static final int MAX_PROVIDER_CACHE_SIZE = 2048;

    private final JsonMapper jsonMapper;
    private final List<ContainerRequestFilter> preMatchingRequestFilters;
    private final List<BoundComponent<ContainerRequestFilter>> requestFilters;
    private final List<BoundComponent<ContainerResponseFilter>> responseFilters;
    private final List<BoundComponent<WriterInterceptor>> writerInterceptors;
    private final List<ContainerRequestFilter> globalRequestFilters;
    private final List<ContainerResponseFilter> globalResponseFilters;
    private final List<WriterInterceptor> globalWriterInterceptors;
    private final List<DynamicFeature> dynamicFeatures;
    private final List<ExceptionMapperEntry> exceptionMappers;
    private final List<RegisteredReader> messageBodyReaders;
    private final List<RegisteredReader> specificMessageBodyReaders;
    private final List<RegisteredWriter> messageBodyWriters;
    private final List<RegisteredWriter> specificMessageBodyWriters;
    private final List<CustomParameterProvider> customParameterProviders;
    private final ExecutorService managedAsyncExecutor;
    private final boolean hasBuiltInJsonMapper;
    private final boolean hasCustomWriters;
    private final ConcurrentHashMap<Class<?>, Optional<ExceptionMapper<?>>> exceptionMapperCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyReader<?>>> readerCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyReader<?>>> specificReaderCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyWriter<?>>> writerCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyWriter<?>>> specificWriterCache = new ConcurrentHashMap<>();

    public ProviderRegistry(
            JsonMapper jsonMapper,
            List<ContainerRequestFilter> requestFilters,
            List<ContainerResponseFilter> responseFilters,
            List<ExceptionMapper<?>> exceptionMappers,
            List<MessageBodyReader<?>> messageBodyReaders,
            List<MessageBodyWriter<?>> messageBodyWriters)
    {
        this(jsonMapper, requestFilters, responseFilters, List.of(), List.of(), exceptionMappers, messageBodyReaders, messageBodyWriters, List.of());
    }

    public ProviderRegistry(
            JsonMapper jsonMapper,
            List<ContainerRequestFilter> requestFilters,
            List<ContainerResponseFilter> responseFilters,
            List<ExceptionMapper<?>> exceptionMappers,
            List<MessageBodyReader<?>> messageBodyReaders,
            List<MessageBodyWriter<?>> messageBodyWriters,
            List<CustomParameterProvider> customParameterProviders)
    {
        this(jsonMapper, requestFilters, responseFilters, List.of(), List.of(), exceptionMappers, messageBodyReaders, messageBodyWriters, customParameterProviders);
    }

    public ProviderRegistry(
            JsonMapper jsonMapper,
            List<ContainerRequestFilter> requestFilters,
            List<ContainerResponseFilter> responseFilters,
            List<WriterInterceptor> writerInterceptors,
            List<DynamicFeature> dynamicFeatures,
            List<ExceptionMapper<?>> exceptionMappers,
            List<MessageBodyReader<?>> messageBodyReaders,
            List<MessageBodyWriter<?>> messageBodyWriters,
            List<CustomParameterProvider> customParameterProviders)
    {
        this(jsonMapper,
                wrapPrioritized(requestFilters),
                wrapPrioritized(responseFilters),
                wrapPrioritized(writerInterceptors),
                dynamicFeatures,
                wrapExceptionMappers(exceptionMappers),
                wrapPrioritized(messageBodyReaders),
                wrapPrioritized(messageBodyWriters),
                customParameterProviders,
                null);
    }

    private static List<ExceptionMapperEntry> wrapExceptionMappers(List<ExceptionMapper<?>> exceptionMappers)
    {
        List<ExceptionMapperEntry> mappers = new ArrayList<>(exceptionMappers.size());
        for (ExceptionMapper<?> mapper : exceptionMappers) {
            mappers.add(new ExceptionMapperEntry(resolveExceptionType(mapper.getClass()), mapper, priorityOf(mapper)));
        }
        return mappers;
    }

    public static ProviderRegistry fromComponents(JsonMapper jsonMapper, Collection<Object> components)
    {
        List<RegisteredComponent> expanded = expandFeatures(components);
        List<Prioritized<ContainerRequestFilter>> reqFilters = new ArrayList<>();
        List<Prioritized<ContainerResponseFilter>> respFilters = new ArrayList<>();
        List<Prioritized<WriterInterceptor>> writerInterceptors = new ArrayList<>();
        List<DynamicFeature> dynamicFeatures = new ArrayList<>();
        List<ExceptionMapperEntry> exceptionMappers = new ArrayList<>();
        List<Prioritized<MessageBodyReader<?>>> readers = new ArrayList<>();
        List<Prioritized<MessageBodyWriter<?>>> writers = new ArrayList<>();
        List<CustomParameterProvider> customParamProviders = new ArrayList<>();
        ExecutorService managedAsyncExecutor = null;

        for (RegisteredComponent entry : expanded) {
            Object component = entry.instance();
            rejectUnsupportedComponent(component);
            int basePriority = priorityOf(component);
            if (component instanceof ContainerRequestFilter filter && entry.matchesContract(ContainerRequestFilter.class)) {
                reqFilters.add(new Prioritized<>(filter, entry.priorityFor(ContainerRequestFilter.class, basePriority)));
            }
            if (component instanceof ContainerResponseFilter filter && entry.matchesContract(ContainerResponseFilter.class)) {
                respFilters.add(new Prioritized<>(filter, entry.priorityFor(ContainerResponseFilter.class, basePriority)));
            }
            if (component instanceof WriterInterceptor interceptor && entry.matchesContract(WriterInterceptor.class)) {
                writerInterceptors.add(new Prioritized<>(interceptor, entry.priorityFor(WriterInterceptor.class, basePriority)));
            }
            if (component instanceof DynamicFeature feature && entry.matchesContract(DynamicFeature.class)) {
                dynamicFeatures.add(feature);
            }
            if (component instanceof ExceptionMapper<?> mapper && entry.matchesContract(ExceptionMapper.class)) {
                exceptionMappers.add(new ExceptionMapperEntry(
                        resolveExceptionType(mapper.getClass()),
                        mapper,
                        entry.priorityFor(ExceptionMapper.class, basePriority)));
            }
            if (component instanceof MessageBodyReader<?> reader && entry.matchesContract(MessageBodyReader.class)) {
                readers.add(new Prioritized<>(reader, entry.priorityFor(MessageBodyReader.class, basePriority)));
            }
            if (component instanceof MessageBodyWriter<?> writer && entry.matchesContract(MessageBodyWriter.class)) {
                writers.add(new Prioritized<>(writer, entry.priorityFor(MessageBodyWriter.class, basePriority)));
            }
            if (component instanceof CustomParameterProvider provider && entry.matchesContract(CustomParameterProvider.class)) {
                customParamProviders.add(provider);
            }
            if (component instanceof ManagedAsyncExecutorProvider executorProvider && entry.matchesContract(ManagedAsyncExecutorProvider.class)) {
                managedAsyncExecutor = executorProvider.getExecutorService();
            }
        }

        return new ProviderRegistry(
                jsonMapper,
                reqFilters,
                respFilters,
                writerInterceptors,
                dynamicFeatures,
                exceptionMappers,
                readers,
                writers,
                customParamProviders,
                managedAsyncExecutor);
    }

    private ProviderRegistry(
            JsonMapper jsonMapper,
            List<Prioritized<ContainerRequestFilter>> requestFilters,
            List<Prioritized<ContainerResponseFilter>> responseFilters,
            List<Prioritized<WriterInterceptor>> writerInterceptors,
            List<DynamicFeature> dynamicFeatures,
            List<ExceptionMapperEntry> exceptionMappers,
            List<Prioritized<MessageBodyReader<?>>> messageBodyReaders,
            List<Prioritized<MessageBodyWriter<?>>> messageBodyWriters,
            List<CustomParameterProvider> customParameterProviders,
            ExecutorService managedAsyncExecutor)
    {
        this.jsonMapper = requireNonNull(jsonMapper, "jsonMapper is null");

        List<Prioritized<ContainerRequestFilter>> pre = new ArrayList<>();
        List<BoundComponent<ContainerRequestFilter>> post = new ArrayList<>();
        List<Prioritized<ContainerRequestFilter>> globalReq = new ArrayList<>();
        for (Prioritized<ContainerRequestFilter> entry : requestFilters) {
            ContainerRequestFilter filter = entry.component();
            if (filter.getClass().isAnnotationPresent(PreMatching.class)) {
                pre.add(entry);
            }
            else {
                Set<Class<? extends Annotation>> bindings = extractNameBindings(filter.getClass());
                post.add(new BoundComponent<>(filter, bindings, entry.priority()));
                if (bindings.isEmpty()) {
                    globalReq.add(entry);
                }
            }
        }
        pre.sort(Comparator.comparingInt(Prioritized::priority));
        post.sort(Comparator.comparingInt(BoundComponent::priority));
        globalReq.sort(Comparator.comparingInt(Prioritized::priority));
        this.preMatchingRequestFilters = pre.stream().map(Prioritized::component).toList();
        this.requestFilters = List.copyOf(post);
        this.globalRequestFilters = globalReq.stream().map(Prioritized::component).toList();

        List<BoundComponent<ContainerResponseFilter>> boundResp = new ArrayList<>(responseFilters.size());
        List<Prioritized<ContainerResponseFilter>> globalResp = new ArrayList<>();
        for (Prioritized<ContainerResponseFilter> entry : responseFilters) {
            ContainerResponseFilter filter = entry.component();
            Set<Class<? extends Annotation>> bindings = extractNameBindings(filter.getClass());
            boundResp.add(new BoundComponent<>(filter, bindings, entry.priority()));
            if (bindings.isEmpty()) {
                globalResp.add(entry);
            }
        }
        boundResp.sort(Comparator.comparingInt((BoundComponent<ContainerResponseFilter> c) -> c.priority()).reversed());
        globalResp.sort(Comparator.comparingInt((Prioritized<ContainerResponseFilter> c) -> c.priority()).reversed());
        this.responseFilters = List.copyOf(boundResp);
        this.globalResponseFilters = globalResp.stream().map(Prioritized::component).toList();

        List<BoundComponent<WriterInterceptor>> boundWriters = new ArrayList<>(writerInterceptors.size());
        List<Prioritized<WriterInterceptor>> globalWriters = new ArrayList<>();
        for (Prioritized<WriterInterceptor> entry : writerInterceptors) {
            WriterInterceptor interceptor = entry.component();
            Set<Class<? extends Annotation>> bindings = extractNameBindings(interceptor.getClass());
            boundWriters.add(new BoundComponent<>(interceptor, bindings, entry.priority()));
            if (bindings.isEmpty()) {
                globalWriters.add(entry);
            }
        }
        boundWriters.sort(Comparator.comparingInt(BoundComponent::priority));
        globalWriters.sort(Comparator.comparingInt(Prioritized::priority));
        this.writerInterceptors = List.copyOf(boundWriters);
        this.globalWriterInterceptors = globalWriters.stream().map(Prioritized::component).toList();

        this.dynamicFeatures = List.copyOf(dynamicFeatures);
        this.exceptionMappers = List.copyOf(exceptionMappers);

        List<RegisteredReader> registeredReaders = new ArrayList<>(messageBodyReaders.size());
        List<RegisteredReader> specificReaders = new ArrayList<>();
        for (Prioritized<MessageBodyReader<?>> p : messageBodyReaders) {
            MessageBodyReader<?> reader = p.component();
            Class<?> declaredType = resolveTypeArgument(reader.getClass(), MessageBodyReader.class).orElse(Object.class);
            RegisteredReader entry = new RegisteredReader(reader, declaredType, parseConsumes(reader.getClass()), p.priority());
            registeredReaders.add(entry);
            if (declaredType != Object.class) {
                specificReaders.add(entry);
            }
        }
        this.messageBodyReaders = List.copyOf(registeredReaders);
        this.specificMessageBodyReaders = List.copyOf(specificReaders);

        List<RegisteredWriter> registeredWriters = new ArrayList<>(messageBodyWriters.size());
        List<RegisteredWriter> specificWriters = new ArrayList<>();
        boolean builtInJson = false;
        boolean customWriterFound = false;
        for (Prioritized<MessageBodyWriter<?>> p : messageBodyWriters) {
            MessageBodyWriter<?> writer = p.component();
            if (writer.getClass() == JaxRsJsonMapper.class) {
                builtInJson = true;
            }
            else {
                customWriterFound = true;
            }
            Class<?> declaredType = resolveTypeArgument(writer.getClass(), MessageBodyWriter.class).orElse(Object.class);
            RegisteredWriter entry = new RegisteredWriter(writer, declaredType, parseProduces(writer.getClass()), p.priority());
            registeredWriters.add(entry);
            if (declaredType != Object.class) {
                specificWriters.add(entry);
            }
        }
        this.messageBodyWriters = List.copyOf(registeredWriters);
        this.specificMessageBodyWriters = List.copyOf(specificWriters);
        this.hasBuiltInJsonMapper = builtInJson;
        this.hasCustomWriters = customWriterFound;

        this.customParameterProviders = List.copyOf(customParameterProviders);
        this.managedAsyncExecutor = managedAsyncExecutor;
    }

    private static void rejectUnsupportedComponent(Object component)
    {
        if (component instanceof ReaderInterceptor) {
            throw new IllegalArgumentException("Unsupported JAX-RS component ReaderInterceptor: " + component.getClass().getName());
        }
        if (component instanceof ParamConverterProvider) {
            throw new IllegalArgumentException("Unsupported JAX-RS component ParamConverterProvider: " + component.getClass().getName());
        }
        if (component instanceof ContextResolver<?>) {
            throw new IllegalArgumentException("Unsupported JAX-RS component ContextResolver: " + component.getClass().getName());
        }
    }

    private static List<RegisteredComponent> expandFeatures(Collection<Object> components)
    {
        List<RegisteredComponent> wrapped = new ArrayList<>(components.size());
        for (Object component : components) {
            if (component != null) {
                wrapped.add(new RegisteredComponent(component, null));
            }
        }
        return expandRegisteredComponents(wrapped, new LinkedHashMap<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    private static List<RegisteredComponent> expandRegisteredComponents(
            List<RegisteredComponent> components,
            Map<String, Object> properties,
            Set<Class<?>> registeredClasses,
            Set<Class<?>> visitedFeatures)
    {
        List<RegisteredComponent> result = new ArrayList<>(components.size());
        for (RegisteredComponent entry : components) {
            Object component = entry.instance();
            if (component == null) {
                continue;
            }
            if (component instanceof Feature feature) {
                if (!visitedFeatures.add(feature.getClass())) {
                    continue;
                }
                SimpleFeatureContext featureContext = new SimpleFeatureContext(properties, registeredClasses);
                if (feature.configure(featureContext)) {
                    result.addAll(expandRegisteredComponents(featureContext.getRegisteredComponents(), properties, registeredClasses, visitedFeatures));
                }
            }
            else {
                result.add(entry);
            }
        }
        return result;
    }

    public MethodProviders resolveForMethod(Class<?> resourceClass, Method resourceMethod)
    {
        Set<Class<? extends Annotation>> methodBindings = new LinkedHashSet<>();
        methodBindings.addAll(extractNameBindings(resourceClass));
        methodBindings.addAll(extractNameBindings(resourceMethod));

        List<Prioritized<ContainerRequestFilter>> req = new ArrayList<>();
        for (BoundComponent<ContainerRequestFilter> entry : requestFilters) {
            if (entry.matches(methodBindings)) {
                req.add(new Prioritized<>(entry.component(), entry.priority()));
            }
        }

        List<Prioritized<ContainerResponseFilter>> resp = new ArrayList<>();
        for (BoundComponent<ContainerResponseFilter> entry : responseFilters) {
            if (entry.matches(methodBindings)) {
                resp.add(new Prioritized<>(entry.component(), entry.priority()));
            }
        }

        List<Prioritized<WriterInterceptor>> writers = new ArrayList<>();
        for (BoundComponent<WriterInterceptor> entry : writerInterceptors) {
            if (entry.matches(methodBindings)) {
                writers.add(new Prioritized<>(entry.component(), entry.priority()));
            }
        }

        if (!dynamicFeatures.isEmpty()) {
            ResourceInfo resourceInfo = new ResourceInfo()
            {
                @Override
                public Method getResourceMethod()
                {
                    return resourceMethod;
                }

                @Override
                public Class<?> getResourceClass()
                {
                    return resourceClass;
                }
            };
            SimpleFeatureContext featureContext = new SimpleFeatureContext();
            for (DynamicFeature dynamicFeature : dynamicFeatures) {
                dynamicFeature.configure(resourceInfo, featureContext);
            }
            for (RegisteredComponent entry : expandRegisteredComponents(featureContext.getRegisteredComponents(), new LinkedHashMap<>(), new LinkedHashSet<>(), new LinkedHashSet<>())) {
                Object registered = entry.instance();
                rejectUnsupportedComponent(registered);
                int basePriority = priorityOf(registered);
                if (registered instanceof ContainerRequestFilter filter && entry.matchesContract(ContainerRequestFilter.class)) {
                    JaxrsContextRegistry.injectAndValidateSingle(filter, this);
                    req.add(new Prioritized<>(filter, entry.priorityFor(ContainerRequestFilter.class, basePriority)));
                }
                if (registered instanceof ContainerResponseFilter filter && entry.matchesContract(ContainerResponseFilter.class)) {
                    JaxrsContextRegistry.injectAndValidateSingle(filter, this);
                    resp.add(new Prioritized<>(filter, entry.priorityFor(ContainerResponseFilter.class, basePriority)));
                }
                if (registered instanceof WriterInterceptor interceptor && entry.matchesContract(WriterInterceptor.class)) {
                    JaxrsContextRegistry.injectAndValidateSingle(interceptor, this);
                    writers.add(new Prioritized<>(interceptor, entry.priorityFor(WriterInterceptor.class, basePriority)));
                }
            }
            req.sort(Comparator.comparingInt(Prioritized::priority));
            resp.sort(Comparator.comparingInt((Prioritized<ContainerResponseFilter> c) -> c.priority()).reversed());
            writers.sort(Comparator.comparingInt(Prioritized::priority));
        }

        return new MethodProviders(
                req.stream().map(Prioritized::component).toList(),
                resp.stream().map(Prioritized::component).toList(),
                writers.stream().map(Prioritized::component).toList());
    }

    public JsonMapper getJsonMapper()
    {
        return jsonMapper;
    }

    public List<ContainerRequestFilter> getPreMatchingRequestFilters()
    {
        return preMatchingRequestFilters;
    }

    public List<ContainerRequestFilter> getRequestFilters()
    {
        return globalRequestFilters;
    }

    public List<ContainerResponseFilter> getResponseFilters()
    {
        return globalResponseFilters;
    }

    public List<WriterInterceptor> getWriterInterceptors()
    {
        return globalWriterInterceptors;
    }

    public boolean hasNoCustomWriters()
    {
        return !hasCustomWriters;
    }

    public boolean hasBuiltInJsonMapper()
    {
        return hasBuiltInJsonMapper;
    }

    public List<Object> getAllProviderInstances()
    {
        List<Object> all = new ArrayList<>();
        all.addAll(preMatchingRequestFilters);
        for (BoundComponent<ContainerRequestFilter> entry : requestFilters) {
            all.add(entry.component());
        }
        for (BoundComponent<ContainerResponseFilter> entry : responseFilters) {
            all.add(entry.component());
        }
        for (BoundComponent<WriterInterceptor> entry : writerInterceptors) {
            all.add(entry.component());
        }
        all.addAll(dynamicFeatures);
        for (ExceptionMapperEntry entry : exceptionMappers) {
            all.add(entry.mapper());
        }
        for (RegisteredReader entry : messageBodyReaders) {
            all.add(entry.reader());
        }
        for (RegisteredWriter entry : messageBodyWriters) {
            all.add(entry.writer());
        }
        all.addAll(customParameterProviders);
        return all;
    }

    public List<CustomParameterProvider> getCustomParameterProviders()
    {
        return customParameterProviders;
    }

    public ExecutorService getManagedAsyncExecutor()
    {
        return managedAsyncExecutor;
    }

    @SuppressWarnings("unchecked")
    public <T extends Throwable> Optional<ExceptionMapper<T>> findExceptionMapper(Class<T> exceptionClass)
    {
        Optional<ExceptionMapper<?>> cached = exceptionMapperCache.computeIfAbsent(exceptionClass, this::lookupExceptionMapper);
        return cached.map(mapper -> (ExceptionMapper<T>) mapper);
    }

    @SuppressWarnings("unchecked")
    public <T> MessageBodyReader<T> findMessageBodyReader(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return (MessageBodyReader<T>) lookupReader(messageBodyReaders, readerCache, type, genericType, annotations, mediaType);
    }

    @SuppressWarnings("unchecked")
    public <T> MessageBodyReader<T> findSpecificMessageBodyReader(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return (MessageBodyReader<T>) lookupReader(specificMessageBodyReaders, specificReaderCache, type, genericType, annotations, mediaType);
    }

    private static MessageBodyReader<?> lookupReader(
            List<RegisteredReader> candidates,
            ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyReader<?>>> cache,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType)
    {
        if (candidates.isEmpty()) {
            return null;
        }
        List<Annotation> annotationList = (annotations == null || annotations.length == 0) ? List.of() : List.of(annotations);
        ProviderCacheKey key = new ProviderCacheKey(type, genericType, annotationList, mediaType);
        Optional<MessageBodyReader<?>> cached = cache.get(key);
        if (cached != null) {
            return cached.orElse(null);
        }
        MessageBodyReader<?> resolved = scanMessageBodyReader(candidates, type, genericType, annotations, mediaType);
        if (cache.size() < MAX_PROVIDER_CACHE_SIZE) {
            cache.putIfAbsent(key, Optional.ofNullable(resolved));
        }
        return resolved;
    }

    private static MessageBodyReader<?> scanMessageBodyReader(
            List<RegisteredReader> candidates,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType)
    {
        RegisteredReader best = null;
        int bestTypeDistance = Integer.MAX_VALUE;
        int bestMediaSpec = -1;
        int bestPriority = Integer.MAX_VALUE;
        for (RegisteredReader candidate : candidates) {
            int mediaSpec = bestMediaTypeSpecificity(candidate.consumes(), mediaType);
            if (mediaSpec < 0 || !candidate.reader().isReadable(type, genericType, annotations, mediaType)) {
                continue;
            }
            int typeDistance = typeDistance(type, candidate.declaredType());
            int priority = candidate.priority();
            if (best == null
                    || typeDistance < bestTypeDistance
                    || (typeDistance == bestTypeDistance && mediaSpec > bestMediaSpec)
                    || (typeDistance == bestTypeDistance && mediaSpec == bestMediaSpec && priority < bestPriority)) {
                best = candidate;
                bestTypeDistance = typeDistance;
                bestMediaSpec = mediaSpec;
                bestPriority = priority;
            }
        }
        return best == null ? null : best.reader();
    }

    @SuppressWarnings("unchecked")
    public <T> MessageBodyWriter<T> findMessageBodyWriter(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return (MessageBodyWriter<T>) lookupWriter(messageBodyWriters, writerCache, type, genericType, annotations, mediaType);
    }

    @SuppressWarnings("unchecked")
    public <T> MessageBodyWriter<T> findSpecificMessageBodyWriter(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
    {
        return (MessageBodyWriter<T>) lookupWriter(specificMessageBodyWriters, specificWriterCache, type, genericType, annotations, mediaType);
    }

    private static MessageBodyWriter<?> lookupWriter(
            List<RegisteredWriter> candidates,
            ConcurrentHashMap<ProviderCacheKey, Optional<MessageBodyWriter<?>>> cache,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType)
    {
        if (candidates.isEmpty()) {
            return null;
        }
        List<Annotation> annotationList = (annotations == null || annotations.length == 0) ? List.of() : List.of(annotations);
        ProviderCacheKey key = new ProviderCacheKey(type, genericType, annotationList, mediaType);
        Optional<MessageBodyWriter<?>> cached = cache.get(key);
        if (cached != null) {
            return cached.orElse(null);
        }
        MessageBodyWriter<?> resolved = scanMessageBodyWriter(candidates, type, genericType, annotations, mediaType);
        if (cache.size() < MAX_PROVIDER_CACHE_SIZE) {
            cache.putIfAbsent(key, Optional.ofNullable(resolved));
        }
        return resolved;
    }

    private static MessageBodyWriter<?> scanMessageBodyWriter(
            List<RegisteredWriter> candidates,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType)
    {
        RegisteredWriter best = null;
        int bestTypeDistance = Integer.MAX_VALUE;
        int bestMediaSpec = -1;
        int bestPriority = Integer.MAX_VALUE;
        for (RegisteredWriter candidate : candidates) {
            int mediaSpec = bestMediaTypeSpecificity(candidate.produces(), mediaType);
            if (mediaSpec < 0 || !candidate.writer().isWriteable(type, genericType, annotations, mediaType)) {
                continue;
            }
            int typeDistance = typeDistance(type, candidate.declaredType());
            int priority = candidate.priority();
            if (best == null
                    || typeDistance < bestTypeDistance
                    || (typeDistance == bestTypeDistance && mediaSpec > bestMediaSpec)
                    || (typeDistance == bestTypeDistance && mediaSpec == bestMediaSpec && priority < bestPriority)) {
                best = candidate;
                bestTypeDistance = typeDistance;
                bestMediaSpec = mediaSpec;
                bestPriority = priority;
            }
        }
        return best == null ? null : best.writer();
    }

    private Optional<ExceptionMapper<?>> lookupExceptionMapper(Class<?> exceptionClass)
    {
        ExceptionMapper<?> best = null;
        int bestDistance = Integer.MAX_VALUE;
        int bestPriority = Integer.MAX_VALUE;
        for (ExceptionMapperEntry entry : exceptionMappers) {
            int dist = inheritanceDistance(exceptionClass, entry.exceptionType());
            if (dist >= 0 && (dist < bestDistance || (dist == bestDistance && entry.priority() < bestPriority))) {
                bestDistance = dist;
                bestPriority = entry.priority();
                best = entry.mapper();
            }
        }
        return Optional.ofNullable(best);
    }

    private static int typeDistance(Class<?> actual, Class<?> declared)
    {
        if (declared == null || declared == Object.class) {
            return Integer.MAX_VALUE;
        }
        if (actual == declared) {
            return 0;
        }
        Deque<Map.Entry<Class<?>, Integer>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new LinkedHashSet<>();
        queue.add(Map.entry(actual, 0));
        visited.add(actual);
        while (!queue.isEmpty()) {
            Map.Entry<Class<?>, Integer> current = queue.poll();
            Class<?> cls = current.getKey();
            int dist = current.getValue();
            Class<?> sup = cls.getSuperclass();
            if (sup != null && sup != Object.class) {
                if (sup == declared) {
                    return dist + 1;
                }
                if (visited.add(sup)) {
                    queue.add(Map.entry(sup, dist + 1));
                }
            }
            for (Class<?> iface : cls.getInterfaces()) {
                if (iface == declared) {
                    return dist + 1;
                }
                if (visited.add(iface)) {
                    queue.add(Map.entry(iface, dist + 1));
                }
            }
        }
        return Integer.MAX_VALUE - 1;
    }

    private static int inheritanceDistance(Class<?> candidate, Class<?> target)
    {
        int distance = 0;
        Class<?> current = candidate;
        while (current != null) {
            if (current == target) {
                return distance;
            }
            current = current.getSuperclass();
            distance++;
        }
        return -1;
    }

    private static Class<?> resolveExceptionType(Class<?> mapperClass)
    {
        Class<?> resolved = resolveTypeArgument(mapperClass, ExceptionMapper.class)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unable to resolve ExceptionMapper type argument for " + mapperClass.getName()));
        if (!Throwable.class.isAssignableFrom(resolved)) {
            throw new IllegalArgumentException(
                    "Resolved ExceptionMapper type argument is not a Throwable: " + resolved.getName() + " on " + mapperClass.getName());
        }
        return resolved;
    }

    private static Optional<Class<?>> resolveTypeArgument(Class<?> concreteClass, Class<?> targetInterface)
    {
        return resolveTypeArgument(concreteClass, targetInterface, Map.of());
    }

    private static Optional<Class<?>> resolveTypeArgument(
            Class<?> current,
            Class<?> targetInterface,
            Map<TypeVariable<?>, Type> typeBindings)
    {
        if (current == null || current == Object.class) {
            return Optional.empty();
        }
        for (Type genericIface : current.getGenericInterfaces()) {
            Optional<Class<?>> found = resolveFromSupertype(genericIface, targetInterface, typeBindings);
            if (found.isPresent()) {
                return found;
            }
        }
        Type genericSuper = current.getGenericSuperclass();
        if (genericSuper != null) {
            return resolveFromSupertype(genericSuper, targetInterface, typeBindings);
        }
        return Optional.empty();
    }

    private static Optional<Class<?>> resolveFromSupertype(
            Type supertype,
            Class<?> targetInterface,
            Map<TypeVariable<?>, Type> outerBindings)
    {
        if (supertype instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> rawClass) {
            Type[] args = pt.getActualTypeArguments();
            if (rawClass == targetInterface && args.length > 0) {
                Type resolved = substitute(args[0], outerBindings);
                return toRawClass(resolved);
            }
            TypeVariable<?>[] typeParams = rawClass.getTypeParameters();
            Map<TypeVariable<?>, Type> nextBindings = new HashMap<>(outerBindings);
            for (int i = 0; i < Math.min(typeParams.length, args.length); i++) {
                nextBindings.put(typeParams[i], substitute(args[i], outerBindings));
            }
            return resolveTypeArgument(rawClass, targetInterface, nextBindings);
        }
        if (supertype instanceof Class<?> rawClass) {
            return resolveTypeArgument(rawClass, targetInterface, outerBindings);
        }
        return Optional.empty();
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings)
    {
        if (type instanceof TypeVariable<?> tv && bindings.containsKey(tv)) {
            return bindings.get(tv);
        }
        return type;
    }

    private static Optional<Class<?>> toRawClass(Type type)
    {
        if (type instanceof Class<?> clazz) {
            return Optional.of(clazz);
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> clazz) {
            return Optional.of(clazz);
        }
        return Optional.empty();
    }

    private static Set<Class<? extends Annotation>> extractNameBindings(Class<?> clazz)
    {
        Set<Class<? extends Annotation>> result = new LinkedHashSet<>();
        for (Annotation ann : clazz.getAnnotations()) {
            if (ann.annotationType().isAnnotationPresent(NameBinding.class)) {
                result.add(ann.annotationType());
            }
        }
        return result;
    }

    private static Set<Class<? extends Annotation>> extractNameBindings(Method method)
    {
        Set<Class<? extends Annotation>> result = new LinkedHashSet<>();
        for (Annotation ann : method.getAnnotations()) {
            if (ann.annotationType().isAnnotationPresent(NameBinding.class)) {
                result.add(ann.annotationType());
            }
        }
        return result;
    }

    private static int priorityOf(Object component)
    {
        Priority priority = findPriorityAnnotation(component.getClass());
        return priority == null ? Priorities.USER : priority.value();
    }

    private static Priority findPriorityAnnotation(Class<?> clazz)
    {
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Priority direct = current.getDeclaredAnnotation(Priority.class);
            if (direct != null) {
                return direct;
            }
        }
        Set<Class<?>> visited = new LinkedHashSet<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Priority fromInterfaces = findPriorityOnInterfaces(current.getInterfaces(), visited);
            if (fromInterfaces != null) {
                return fromInterfaces;
            }
        }
        return null;
    }

    private static Priority findPriorityOnInterfaces(Class<?>[] interfaces, Set<Class<?>> visited)
    {
        for (Class<?> iface : interfaces) {
            if (!visited.add(iface)) {
                continue;
            }
            Priority direct = iface.getDeclaredAnnotation(Priority.class);
            if (direct != null) {
                return direct;
            }
            Priority parent = findPriorityOnInterfaces(iface.getInterfaces(), visited);
            if (parent != null) {
                return parent;
            }
        }
        return null;
    }

    private static <T> List<Prioritized<T>> wrapPrioritized(List<T> items)
    {
        List<Prioritized<T>> list = new ArrayList<>(items.size());
        for (T item : items) {
            list.add(new Prioritized<>(item, priorityOf(item)));
        }
        return list;
    }

    private static List<MediaType> parseConsumes(Class<?> providerClass)
    {
        Consumes annotation = providerClass.getAnnotation(Consumes.class);
        return parseProviderMediaTypes(annotation == null ? null : annotation.value());
    }

    private static List<MediaType> parseProduces(Class<?> providerClass)
    {
        Produces annotation = providerClass.getAnnotation(Produces.class);
        return parseProviderMediaTypes(annotation == null ? null : annotation.value());
    }

    private static List<MediaType> parseProviderMediaTypes(String[] raw)
    {
        if (raw == null || raw.length == 0) {
            return List.of();
        }
        List<MediaType> result = new ArrayList<>(raw.length);
        for (String entry : raw) {
            for (String token : HeaderUtil.splitOutsideQuotes(entry, ',')) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    result.add(MediaType.valueOf(trimmed));
                }
            }
        }
        return List.copyOf(result);
    }

    private static int bestMediaTypeSpecificity(List<MediaType> declared, MediaType actual)
    {
        if (declared.isEmpty()) {
            return 0;
        }
        if (actual == null) {
            return 0;
        }
        int best = -1;
        for (MediaType candidate : declared) {
            if (candidate.isCompatible(actual)) {
                int spec = (candidate.isWildcardType() ? 0 : 2) + (candidate.isWildcardSubtype() ? 0 : 1);
                if (spec > best) {
                    best = spec;
                }
            }
        }
        return best;
    }

    private record Prioritized<T>(T component, int priority) {}

    private record BoundComponent<T>(T component, Set<Class<? extends Annotation>> nameBindings, int priority)
    {
        boolean matches(Set<Class<? extends Annotation>> targetBindings)
        {
            return nameBindings.isEmpty() || targetBindings.containsAll(nameBindings);
        }
    }

    private record RegisteredReader(MessageBodyReader<?> reader, Class<?> declaredType, List<MediaType> consumes, int priority) {}

    private record RegisteredWriter(MessageBodyWriter<?> writer, Class<?> declaredType, List<MediaType> produces, int priority) {}

    private record ExceptionMapperEntry(Class<?> exceptionType, ExceptionMapper<?> mapper, int priority) {}

    private record ProviderCacheKey(Class<?> type, Type genericType, List<Annotation> annotations, MediaType mediaType) {}
}
