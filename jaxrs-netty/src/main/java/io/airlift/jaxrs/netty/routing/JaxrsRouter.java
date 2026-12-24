package io.airlift.jaxrs.netty.routing;

import io.airlift.jaxrs.ProgrammaticRoute;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.routing.PathTemplate.CatchAllSegment;
import io.airlift.jaxrs.netty.routing.PathTemplate.LiteralSegment;
import io.airlift.jaxrs.netty.routing.PathTemplate.ParamGroup;
import io.airlift.jaxrs.netty.routing.PathTemplate.ParamSegment;
import io.airlift.jaxrs.netty.routing.PathTemplate.RegexSegment;
import io.airlift.jaxrs.netty.routing.PathTemplate.Segment;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker.ProduceMatch;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

import static java.util.Objects.requireNonNull;

public final class JaxrsRouter
{
    public sealed interface RouteMatch
            permits Matched,
                    MethodNotAllowed,
                    NotAcceptable,
                    NotFound,
                    OptionsMatch,
                    UnsupportedMediaType {}

    public record OptionsMatch(Set<String> allowedMethods)
            implements RouteMatch {}

    public record Matched(
            ResourceMethodInvoker invoker,
            Map<String, String> pathParams,
            MediaType negotiatedMediaType,
            boolean headFallback)
            implements RouteMatch {}

    public record NotFound()
            implements RouteMatch {}

    public record MethodNotAllowed(Set<String> allowedMethods)
            implements RouteMatch {}

    public record UnsupportedMediaType()
            implements RouteMatch {}

    public record NotAcceptable()
            implements RouteMatch {}

    private static final NotFound NOT_FOUND = new NotFound();
    private static final UnsupportedMediaType UNSUPPORTED_MEDIA_TYPE = new UnsupportedMediaType();
    private static final NotAcceptable NOT_ACCEPTABLE = new NotAcceptable();
    private static final List<MediaType> WILDCARD_ACCEPT = List.of(MediaType.WILDCARD_TYPE);

    private final RouteNode root = new RouteNode();
    private final Map<String, RouteNode> exactStaticRoutes = new HashMap<>();
    private final ProviderRegistry providers;
    private final Set<Class<?>> registeredResourceClasses = new LinkedHashSet<>();
    private final List<ResourceMethodInvoker> registeredInvokers = new ArrayList<>();

    public JaxrsRouter(List<Object> resources, ProviderRegistry providers)
    {
        this.providers = requireNonNull(providers, "providers is null");
        for (Object resource : resources) {
            registerResource(resource);
        }
        JaxrsContextRegistry.injectAndValidate(resources, providers);
        root.freeze();
    }

    public static JaxrsRouter empty()
    {
        return new JaxrsRouter(
                List.of(),
                new ProviderRegistry(JsonMapper.builder().build(), List.of(), List.of(), List.of(), List.of(), List.of()));
    }

    public static JaxrsRouter fromComponents(JsonMapper jsonMapper, Collection<Object> components)
    {
        ProviderRegistry providers = ProviderRegistry.fromComponents(jsonMapper, components);
        List<Object> resources = new ArrayList<>();
        for (Object component : components) {
            if (component != null) {
                resources.add(component);
            }
        }
        return new JaxrsRouter(resources, providers);
    }

    public Set<Class<?>> getRegisteredResourceClasses()
    {
        return Collections.unmodifiableSet(registeredResourceClasses);
    }

    public List<ResourceMethodInvoker> getRegisteredInvokers()
    {
        return Collections.unmodifiableList(registeredInvokers);
    }

    public boolean isEmpty()
    {
        return registeredInvokers.isEmpty();
    }

    public ProviderRegistry getProviders()
    {
        return providers;
    }

    private void registerResource(Object resource)
    {
        if (resource instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                if (element != null) {
                    registerResource(element);
                }
            }
            return;
        }
        if (resource instanceof ProgrammaticRoute route) {
            PathTemplate template = PathTemplate.parse(route.path(), "");
            ResourceMethodInvoker invoker = ResourceMethodInvoker.compile(
                    route.resourceInstance(),
                    route.resourceInstance().getClass(),
                    route.method(),
                    route.httpMethod(),
                    template,
                    route.consumes(),
                    route.produces(),
                    route.nonBlocking(),
                    route.managedAsync(),
                    providers);
            RouteNode node = insertRoute(template, invoker);
            registeredResourceClasses.add(route.resourceInstance().getClass());
            registeredInvokers.add(invoker);
            if (template.getParamCount() == 0) {
                exactStaticRoutes.put(normalizeUnreservedEscapes(template.getTemplate()), node);
            }
            return;
        }

        Class<?> clazz = resource.getClass();
        Path classPathAnn = findClassPathAnnotation(clazz);
        String classPath = classPathAnn == null ? "" : classPathAnn.value();
        boolean registeredAny = false;

        for (Method method : clazz.getMethods()) {
            if (method.isBridge() || method.isSynthetic() || method.getDeclaringClass() == Object.class) {
                continue;
            }
            Method annotationSource = findAnnotatedMethod(clazz, method);
            String httpMethod = findHttpMethod(annotationSource);
            Path methodPathAnn = annotationSource.getAnnotation(Path.class);
            if (httpMethod == null) {
                if (methodPathAnn != null) {
                    throw new IllegalArgumentException(
                            "Sub-resource locators are not supported: " + clazz.getName() + "#" + method.getName());
                }
                continue;
            }
            if (classPathAnn == null && methodPathAnn == null) {
                continue;
            }
            String methodPath = methodPathAnn == null ? "" : methodPathAnn.value();
            PathTemplate template = PathTemplate.parse(classPath, methodPath);
            ResourceMethodInvoker invoker = ResourceMethodInvoker.compile(resource, clazz, method, annotationSource, httpMethod, template, providers);
            RouteNode node = insertRoute(template, invoker);
            registeredInvokers.add(invoker);
            registeredAny = true;
            if (template.getParamCount() == 0) {
                exactStaticRoutes.put(normalizeUnreservedEscapes(template.getTemplate()), node);
            }
        }
        if (registeredAny) {
            registeredResourceClasses.add(clazz);
        }
    }

    private RouteNode insertRoute(PathTemplate template, ResourceMethodInvoker invoker)
    {
        RouteNode current = root;
        for (Segment segment : template.getSegments()) {
            current = current.getOrCreateChild(segment);
        }
        current.addInvoker(invoker, template);
        return current;
    }

    public RouteMatch matchDirect(String httpMethod, String rawPath, HttpHeaders nettyHeaders)
    {
        return matchDirect(httpMethod, rawPath, nettyHeaders, false);
    }

    /**
     * Direct-path entry point for Netty requests: avoids parsing Accept/Content-Type
     * headers and avoids splitting segments when static or unambiguous trie paths match.
     */
    public RouteMatch matchDirect(String httpMethod, String rawPath, HttpHeaders nettyHeaders, boolean hasEntity)
    {
        String normalizedPath = normalizeUnreservedEscapes(rawPath);

        // 1. O(1) exact static route lookup
        RouteNode exactNode = exactStaticRoutes.get(normalizedPath);
        if (exactNode != null) {
            RouteMatch match = matchNodeDirect(exactNode, httpMethod, Map.of(), nettyHeaders, hasEntity);
            if (match instanceof Matched) {
                return match;
            }
        }

        // 2. Zero-list linear trie walk for unambiguous literal + single-param paths (e.g., /v1/bench/{id})
        RouteMatch directTrie = matchTrieUnambiguous(rawPath, httpMethod, nettyHeaders, hasEntity);
        if (directTrie != null) {
            return directTrie;
        }

        // 3. Full backtracking JAX-RS matching
        NettyHttpHeaders jaxrsHeaders = new NettyHttpHeaders(nettyHeaders);
        return match(httpMethod, rawPath, jaxrsHeaders.getMediaType(), jaxrsHeaders.getAcceptableMediaTypes(), hasEntity);
    }

    private RouteMatch matchTrieUnambiguous(String rawPath, String httpMethod, HttpHeaders nettyHeaders, boolean hasEntity)
    {
        RouteNode current = root;
        String singleParamName = null;
        String singleParamValue = null;
        Map<String, String> multiParams = null;

        int len = rawPath.length();
        int i = 0;
        while (i < len) {
            while (i < len && rawPath.charAt(i) == '/') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            while (i < len && rawPath.charAt(i) != '/') {
                i++;
            }
            String seg = rawPath.substring(start, i);
            String normalizedSeg = normalizeUnreservedEscapes(seg);

            RouteNode literal = current.literalChildren.get(normalizedSeg);
            if (literal != null) {
                // Only take unambiguous fast path if no dynamic siblings could also match
                if (!current.dynamicChildren.isEmpty()) {
                    return null;
                }
                current = literal;
                continue;
            }

            if (current.dynamicChildren.size() != 1) {
                return null;
            }
            DynamicChild only = current.dynamicChildren.getFirst();
            if (!(only.segment() instanceof ParamSegment param) || !param.matches(seg)) {
                return null;
            }
            if (singleParamName == null) {
                singleParamName = param.paramName();
                singleParamValue = seg;
            }
            else {
                if (multiParams == null) {
                    multiParams = new HashMap<>(4);
                    multiParams.put(singleParamName, singleParamValue);
                }
                multiParams.put(param.paramName(), seg);
            }
            current = only.node();
        }

        if (current.invokersByMethod.isEmpty()) {
            return current.dynamicChildren.isEmpty() ? NOT_FOUND : null;
        }

        // Fall back to full matching if an empty-matching catch-all child exists here
        for (DynamicChild child : current.dynamicChildren) {
            if (child.segment() instanceof CatchAllSegment catchAll && catchAll.regex().matcher("").matches()) {
                return null;
            }
        }

        Map<String, String> pathParams;
        if (multiParams != null) {
            pathParams = multiParams;
        }
        else if (singleParamName != null) {
            pathParams = Map.of(singleParamName, singleParamValue);
        }
        else {
            pathParams = Map.of();
        }
        return matchNodeDirect(current, httpMethod, pathParams, nettyHeaders, hasEntity);
    }

    private static RouteMatch matchNodeDirect(
            RouteNode node,
            String httpMethod,
            Map<String, String> pathParams,
            HttpHeaders nettyHeaders,
            boolean hasEntity)
    {
        List<ResourceMethodInvoker> invokers = node.invokersByMethod.get(httpMethod);
        boolean headFallback = false;
        if ((invokers == null || invokers.isEmpty()) && "HEAD".equals(httpMethod)) {
            invokers = node.invokersByMethod.get("GET");
            headFallback = invokers != null && !invokers.isEmpty();
        }
        if (invokers == null || invokers.isEmpty()) {
            Set<String> allowed = new LinkedHashSet<>(node.invokersByMethod.keySet());
            if (node.invokersByMethod.containsKey("GET")) {
                allowed.add("HEAD");
            }
            allowed.add("OPTIONS");
            if ("OPTIONS".equals(httpMethod)) {
                return new OptionsMatch(allowed);
            }
            return new MethodNotAllowed(allowed);
        }

        List<String> acceptHeaders = nettyHeaders.getAll(HttpHeaderNames.ACCEPT);
        boolean wildcardOnlyAccept = acceptHeaders.isEmpty()
                || (acceptHeaders.size() == 1 && "*/*".equals(acceptHeaders.getFirst().trim()));

        // Ultra-fast single invoker path when no Accept/Content-Type negotiation is required
        if (invokers.size() == 1) {
            ResourceMethodInvoker invoker = invokers.getFirst();
            if (invoker.getConsumes().isEmpty() && wildcardOnlyAccept) {
                return new Matched(invoker, pathParams, invoker.getDefaultProduceMediaType(), headFallback);
            }
        }

        String contentTypeHeader = nettyHeaders.get(HttpHeaderNames.CONTENT_TYPE);
        MediaType contentType = contentTypeHeader == null ? null : MediaType.valueOf(contentTypeHeader);
        List<MediaType> acceptable = wildcardOnlyAccept
                ? WILDCARD_ACCEPT
                : new NettyHttpHeaders(nettyHeaders).getAcceptableMediaTypes();

        return selectBestInvoker(invokers, pathParams, headFallback, contentType, acceptable, hasEntity);
    }

    public RouteMatch match(String httpMethod, String rawPath, MediaType contentType, List<MediaType> acceptableMediaTypes)
    {
        return match(httpMethod, rawPath, contentType, acceptableMediaTypes, false);
    }

    public RouteMatch match(String httpMethod, String rawPath, MediaType contentType, List<MediaType> acceptableMediaTypes, boolean hasEntity)
    {
        List<String> segments = new ArrayList<>(4);
        int len = rawPath.length();
        int[] segStarts = new int[4];
        int[] segEnds = new int[4];
        int segCount = 0;
        int i = 0;
        while (i < len) {
            while (i < len && rawPath.charAt(i) == '/') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            while (i < len && rawPath.charAt(i) != '/') {
                i++;
            }
            if (segCount == segStarts.length) {
                segStarts = Arrays.copyOf(segStarts, segStarts.length * 2);
                segEnds = Arrays.copyOf(segEnds, segEnds.length * 2);
            }
            segStarts[segCount] = start;
            segEnds[segCount] = i;
            segCount++;
            segments.add(rawPath.substring(start, i));
        }

        List<CandidateMatch> candidates = new ArrayList<>(2);
        matchRecursive(root, rawPath, segments, segStarts, segEnds, 0, null, candidates);

        if (candidates.isEmpty()) {
            return NOT_FOUND;
        }

        // Rank matching paths by whole-template specificity (JAX-RS §3.7.2)
        if (candidates.size() > 1) {
            candidates.sort(Comparator.comparing(c -> c.node().bestTemplate));
        }

        Set<String> allowed = new LinkedHashSet<>();
        boolean methodMatched = false;
        boolean consumesMatched = false;

        for (CandidateMatch candidate : candidates) {
            List<ResourceMethodInvoker> invokers = candidate.node().invokersByMethod.get(httpMethod);
            boolean headFallback = false;
            if ((invokers == null || invokers.isEmpty()) && "HEAD".equals(httpMethod)) {
                invokers = candidate.node().invokersByMethod.get("GET");
                headFallback = invokers != null && !invokers.isEmpty();
            }
            allowed.addAll(candidate.node().invokersByMethod.keySet());
            if (candidate.node().invokersByMethod.containsKey("GET")) {
                allowed.add("HEAD");
            }
            if (invokers == null || invokers.isEmpty()) {
                continue;
            }
            methodMatched = true;
            RouteMatch selected = selectBestInvoker(invokers, candidate.pathParams(), headFallback, contentType, acceptableMediaTypes, hasEntity);
            if (selected instanceof Matched) {
                return selected;
            }
            if (selected instanceof NotAcceptable) {
                consumesMatched = true;
            }
        }

        if (!methodMatched) {
            allowed.add("OPTIONS");
            if ("OPTIONS".equals(httpMethod)) {
                return new OptionsMatch(allowed);
            }
            return new MethodNotAllowed(allowed);
        }
        if (!consumesMatched) {
            return UNSUPPORTED_MEDIA_TYPE;
        }
        return NOT_ACCEPTABLE;
    }

    private static RouteMatch selectBestInvoker(
            List<ResourceMethodInvoker> invokers,
            Map<String, String> pathParams,
            boolean headFallback,
            MediaType contentType,
            List<MediaType> acceptable,
            boolean hasEntity)
    {
        boolean consumesMatched = false;
        ResourceMethodInvoker bestInvoker = null;
        ProduceMatch bestProduce = null;
        for (ResourceMethodInvoker invoker : invokers) {
            if (!invoker.consumesCompatible(contentType, hasEntity)) {
                continue;
            }
            consumesMatched = true;
            ProduceMatch match = invoker.negotiateProduceMatch(acceptable);
            if (match != null && (bestProduce == null || match.compareTo(bestProduce) < 0)) {
                bestProduce = match;
                bestInvoker = invoker;
            }
        }
        if (bestInvoker != null) {
            return new Matched(bestInvoker, pathParams, bestProduce.mediaType(), headFallback);
        }
        return consumesMatched ? NOT_ACCEPTABLE : UNSUPPORTED_MEDIA_TYPE;
    }

    private static void matchRecursive(
            RouteNode node,
            String rawPath,
            List<String> segments,
            int[] segStarts,
            int[] segEnds,
            int index,
            Map<String, String> pathParams,
            List<CandidateMatch> results)
    {
        if (index == segments.size()) {
            if (!node.invokersByMethod.isEmpty()) {
                results.add(new CandidateMatch(node, pathParams == null ? Map.of() : pathParams));
            }
            for (DynamicChild child : node.dynamicChildren) {
                if (child.segment() instanceof CatchAllSegment catchAll
                        && !child.node().invokersByMethod.isEmpty()
                        && catchAll.regex().matcher("").matches()) {
                    results.add(new CandidateMatch(child.node(), putParam(pathParams, catchAll.paramName(), "")));
                }
            }
            return;
        }

        String currentSegment = segments.get(index);
        String normalizedSegment = normalizeUnreservedEscapes(currentSegment);

        RouteNode literalChild = node.literalChildren.get(normalizedSegment);
        if (literalChild != null) {
            matchRecursive(literalChild, rawPath, segments, segStarts, segEnds, index + 1, pathParams, results);
        }

        for (DynamicChild child : node.dynamicChildren) {
            Segment seg = child.segment();
            if (seg instanceof ParamSegment param) {
                if (param.matches(currentSegment)) {
                    Map<String, String> nextParams = putParam(pathParams, param.paramName(), currentSegment);
                    matchRecursive(child.node(), rawPath, segments, segStarts, segEnds, index + 1, nextParams, results);
                }
            }
            else if (seg instanceof RegexSegment regexSeg) {
                Matcher matcher = regexSeg.pattern().matcher(currentSegment);
                if (matcher.matches()) {
                    Map<String, String> nextParams = pathParams == null ? new HashMap<>(4) : new HashMap<>(pathParams);
                    for (ParamGroup group : regexSeg.paramGroups()) {
                        nextParams.put(group.name(), matcher.group(group.groupIndex()));
                    }
                    matchRecursive(child.node(), rawPath, segments, segStarts, segEnds, index + 1, nextParams, results);
                }
            }
            else if (seg instanceof CatchAllSegment catchAll) {
                boolean hasChildren = !child.node().literalChildren.isEmpty() || !child.node().dynamicChildren.isEmpty();
                int minEnd = hasChildren ? index + 1 : segments.size();
                for (int end = segments.size(); end >= minEnd; end--) {
                    String remainder = rawPath.substring(segStarts[index], segEnds[end - 1]);
                    if (catchAll.regex().matcher(remainder).matches()) {
                        Map<String, String> nextParams = putParam(pathParams, catchAll.paramName(), remainder);
                        if (end == segments.size() && !child.node().invokersByMethod.isEmpty()) {
                            results.add(new CandidateMatch(child.node(), nextParams));
                        }
                        if (hasChildren && end < segments.size()) {
                            matchRecursive(child.node(), rawPath, segments, segStarts, segEnds, end, nextParams, results);
                        }
                    }
                }
            }
        }
    }

    private static String normalizeUnreservedEscapes(String input)
    {
        int pct = input.indexOf('%');
        if (pct < 0) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int len = input.length();
        int i = 0;
        while (i < len) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    int decoded = (hi << 4) | lo;
                    if (isUnreservedAscii(decoded)) {
                        sb.append((char) decoded);
                        i += 3;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static boolean isUnreservedAscii(int c)
    {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }

    private static Map<String, String> putParam(Map<String, String> existing, String key, String value)
    {
        if (existing == null) {
            return Map.of(key, value);
        }
        Map<String, String> next = new HashMap<>(existing.size() + 2);
        next.putAll(existing);
        next.put(key, value);
        return next;
    }

    private static Path findClassPathAnnotation(Class<?> clazz)
    {
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Path path = current.getAnnotation(Path.class);
            if (path != null) {
                return path;
            }
            for (Class<?> iface : current.getInterfaces()) {
                Path ifacePath = findClassPathAnnotation(iface);
                if (ifacePath != null) {
                    return ifacePath;
                }
            }
        }
        return null;
    }

    private static Method findAnnotatedMethod(Class<?> clazz, Method method)
    {
        if (hasJaxrsMethodAnnotation(method)) {
            return method;
        }
        for (Class<?> current = clazz.getSuperclass(); current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method superMethod = current.getDeclaredMethod(method.getName(), method.getParameterTypes());
                if (hasJaxrsMethodAnnotation(superMethod)) {
                    return superMethod;
                }
            }
            catch (NoSuchMethodException ignored) {
            }
        }
        for (Class<?> iface : collectInterfaces(clazz)) {
            try {
                Method ifaceMethod = iface.getMethod(method.getName(), method.getParameterTypes());
                if (hasJaxrsMethodAnnotation(ifaceMethod)) {
                    return ifaceMethod;
                }
            }
            catch (NoSuchMethodException ignored) {
            }
        }
        return method;
    }

    private static Set<Class<?>> collectInterfaces(Class<?> clazz)
    {
        Set<Class<?>> result = new LinkedHashSet<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Class<?> iface : current.getInterfaces()) {
                if (result.add(iface)) {
                    result.addAll(collectInterfaces(iface));
                }
            }
        }
        return result;
    }

    private static boolean hasJaxrsMethodAnnotation(Method method)
    {
        return findHttpMethod(method) != null || method.isAnnotationPresent(Path.class);
    }

    private static String findHttpMethod(Method method)
    {
        for (Annotation annotation : method.getAnnotations()) {
            HttpMethod httpMethod = annotation.annotationType().getAnnotation(HttpMethod.class);
            if (httpMethod != null) {
                return httpMethod.value();
            }
        }
        return null;
    }

    private record CandidateMatch(RouteNode node, Map<String, String> pathParams) {}

    private record DynamicChild(Segment segment, RouteNode node) {}

    private static final class RouteNode
    {
        private final Map<String, RouteNode> literalChildren = new HashMap<>();
        private final List<DynamicChild> dynamicChildren = new ArrayList<>();
        private final Map<String, List<ResourceMethodInvoker>> invokersByMethod = new LinkedHashMap<>();
        private PathTemplate bestTemplate;

        RouteNode getOrCreateChild(Segment segment)
        {
            if (segment instanceof LiteralSegment literal) {
                return literalChildren.computeIfAbsent(normalizeUnreservedEscapes(literal.value()), _ -> new RouteNode());
            }
            for (DynamicChild child : dynamicChildren) {
                if (child.segment().equals(segment)) {
                    return child.node();
                }
            }
            RouteNode childNode = new RouteNode();
            dynamicChildren.add(new DynamicChild(segment, childNode));
            return childNode;
        }

        void addInvoker(ResourceMethodInvoker invoker, PathTemplate template)
        {
            invokersByMethod.computeIfAbsent(invoker.getHttpMethod(), _ -> new ArrayList<>(1)).add(invoker);
            if (bestTemplate == null || template.compareTo(bestTemplate) < 0) {
                bestTemplate = template;
            }
        }

        void freeze()
        {
            dynamicChildren.sort(Comparator.comparingInt((DynamicChild c) -> c.segment().priority()).reversed());
            for (RouteNode child : literalChildren.values()) {
                child.freeze();
            }
            for (DynamicChild child : dynamicChildren) {
                child.node().freeze();
            }
        }
    }
}
