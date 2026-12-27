package io.airlift.jaxrs.netty.routing;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.jaxrs.ProgrammaticRoute;
import io.airlift.jaxrs.RemoteAddress;
import io.airlift.jaxrs.RemoteAddressFeature;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Providers;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;

import static java.util.Collections.newSetFromMap;

/**
 * Manages thread-local request-scoped {@code @Context} proxies injected into singleton
 * JAX-RS resources and providers, and rejects unsupported {@code @Context} field types at startup.
 */
public final class JaxrsContextRegistry
{
    public interface Scope
            extends AutoCloseable
    {
        @Override
        void close();
    }

    private record Snapshot(NettyContainerRequestContext requestContext, Providers providers) {}

    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private JaxrsContextRegistry() {}

    public static Scope push(NettyContainerRequestContext requestContext, ProviderRegistry providerRegistry)
    {
        Snapshot previous = CURRENT.get();
        CURRENT.set(new Snapshot(requestContext, new RegistryProviders(providerRegistry)));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            }
            else {
                CURRENT.set(previous);
            }
        };
    }

    public static boolean hasContextFields(Class<?> clazz)
    {
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && field.isAnnotationPresent(Context.class)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void injectAndValidate(Collection<Object> resources, ProviderRegistry providerRegistry)
    {
        Providers providers = new RegistryProviders(providerRegistry);
        Set<Object> visited = newSetFromMap(new IdentityHashMap<>());
        for (Object resource : resources) {
            injectRecursive(resource, providers, visited);
        }
        for (Object provider : providerRegistry.getAllProviderInstances()) {
            injectRecursive(provider, providers, visited);
        }
    }

    public static void injectAndValidateSingle(Object component, ProviderRegistry providerRegistry)
    {
        if (component == null) {
            return;
        }
        injectRecursive(component, new RegistryProviders(providerRegistry), newSetFromMap(new IdentityHashMap<>()));
    }

    private static void injectRecursive(Object component, Providers providers, Set<Object> visited)
    {
        if (component == null) {
            return;
        }
        if (component instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                injectRecursive(element, providers, visited);
            }
            return;
        }
        if (component instanceof ProgrammaticRoute route) {
            injectRecursive(route.resourceInstance(), providers, visited);
            return;
        }
        if (!visited.add(component)) {
            return;
        }
        Class<?> clazz = component.getClass();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !field.isAnnotationPresent(Context.class)) {
                    continue;
                }
                Object value = createContextValue(field, providers);
                field.setAccessible(true);
                try {
                    field.set(component, value);
                }
                catch (IllegalAccessException e) {
                    throw new IllegalStateException("Failed to inject @Context field " + field.getDeclaringClass().getName() + "#" + field.getName(), e);
                }
            }
        }
    }

    private static Object createContextValue(Field field, Providers providers)
    {
        Class<?> type = field.getType();
        if (type == RemoteAddress.class) {
            return proxy(RemoteAddress.class, () -> {
                NettyContainerRequestContext ctx = currentRequestContext();
                return ctx != null && ctx.getProperty(RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE) instanceof RemoteAddress addr
                        ? addr
                        : RemoteAddress.empty();
            });
        }
        if (type == HttpHeaders.class) {
            return proxy(HttpHeaders.class, () -> requireRequestContext().getNettyHttpHeaders());
        }
        if (type == UriInfo.class) {
            return proxy(UriInfo.class, () -> requireRequestContext().getUriInfo());
        }
        if (type == SecurityContext.class) {
            return proxy(SecurityContext.class, () -> requireRequestContext().getSecurityContext());
        }
        if (type == Request.class) {
            return proxy(Request.class, () -> requireRequestContext().getRequest());
        }
        if (type == HttpRequest.class) {
            return proxy(HttpRequest.class, () -> {
                HttpRequest req = requireRequestContext().getHttpRequest();
                if (req == null) {
                    throw new IllegalStateException("No active HttpRequest for @Context injection");
                }
                return req;
            });
        }
        if (type == HttpResponse.class) {
            return proxy(HttpResponse.class, () -> {
                HttpResponse resp = requireRequestContext().getHttpResponse();
                if (resp == null) {
                    throw new IllegalStateException("No active HttpResponse for @Context injection");
                }
                return resp;
            });
        }
        if (type == ResourceInfo.class) {
            return proxy(ResourceInfo.class, () -> {
                ResourceMethodInvoker invoker = requireRequestContext().getMatchedInvoker();
                return new ResourceInfo()
                {
                    @Override
                    public Method getResourceMethod()
                    {
                        return invoker == null ? null : invoker.getMethod();
                    }

                    @Override
                    public Class<?> getResourceClass()
                    {
                        return invoker == null ? null : invoker.getResourceInstance().getClass();
                    }
                };
            });
        }
        if (type == Providers.class) {
            return proxy(Providers.class, () -> {
                Snapshot snapshot = CURRENT.get();
                return snapshot != null ? snapshot.providers() : providers;
            });
        }
        throw new IllegalArgumentException(
                "Unsupported @Context field type %s on %s#%s".formatted(
                        type.getName(),
                        field.getDeclaringClass().getName(),
                        field.getName()));
    }

    private static NettyContainerRequestContext currentRequestContext()
    {
        Snapshot snapshot = CURRENT.get();
        return snapshot == null ? null : snapshot.requestContext();
    }

    private static NettyContainerRequestContext requireRequestContext()
    {
        NettyContainerRequestContext ctx = currentRequestContext();
        if (ctx == null) {
            throw new IllegalStateException("No active JAX-RS request for @Context field access");
        }
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, Supplier<T> delegateSupplier)
    {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[] {iface},
                (_, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "JaxrsContextProxy[" + iface.getSimpleName() + "]";
                            case "hashCode" -> System.identityHashCode(delegateSupplier);
                            case "equals" -> false;
                            default -> method.invoke(delegateSupplier, args);
                        };
                    }
                    Object target = delegateSupplier.get();
                    try {
                        return method.invoke(target, args);
                    }
                    catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static final class RegistryProviders
            implements Providers
    {
        private final ProviderRegistry registry;

        private RegistryProviders(ProviderRegistry registry)
        {
            this.registry = registry;
        }

        @Override
        public <T> MessageBodyReader<T> getMessageBodyReader(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
        {
            return registry.findMessageBodyReader(type, genericType, annotations, mediaType);
        }

        @Override
        public <T> MessageBodyWriter<T> getMessageBodyWriter(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType)
        {
            return registry.findMessageBodyWriter(type, genericType, annotations, mediaType);
        }

        @Override
        public <T extends Throwable> ExceptionMapper<T> getExceptionMapper(Class<T> type)
        {
            return registry.findExceptionMapper(type).orElse(null);
        }

        @Override
        public <T> ContextResolver<T> getContextResolver(Class<T> contextType, MediaType mediaType)
        {
            return null;
        }
    }
}
