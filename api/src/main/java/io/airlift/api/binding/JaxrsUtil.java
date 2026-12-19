package io.airlift.api.binding;

import io.airlift.api.ApiPolyResource;
import io.airlift.api.ApiResource;
import io.airlift.api.ApiService;
import io.airlift.api.model.ModelMethod;
import io.airlift.api.model.ModelService;
import io.airlift.api.model.ModelServices;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.Objects.requireNonNull;

public class JaxrsUtil
{
    private static final Map<Method, Optional<ModelMethod>> cache = new ConcurrentHashMap<>();
    private static final Map<ModelMethod, Optional<ModelService>> methodToServiceMap = new ConcurrentHashMap<>();

    private JaxrsUtil() {}

    public static boolean isApiService(ContainerRequestContext requestContext)
    {
        return findApiResourceMethod(requestContext).isPresent();
    }

    public static boolean isApiResource(Type type)
    {
        return (type instanceof Class<?> clazz) && isApiResource(clazz);
    }

    public static boolean isApiResource(Class<?> clazz)
    {
        return (clazz.getAnnotation(ApiResource.class) != null) || (clazz.getAnnotation(ApiPolyResource.class) != null);
    }

    public static Optional<ModelMethod> findApiServiceMethod(ContainerRequestContext requestContext, ModelServices modelServices)
    {
        return findApiResourceMethod(requestContext)
                .stream()
                .flatMap(resourceMethod -> findApiService(resourceMethod, modelServices).stream())
                .findFirst();
    }

    public static Optional<ApiServiceWithMethod> findApiServiceWithMethod(ContainerRequestContext requestContext, ModelServices modelServices)
    {
        return findApiServiceMethod(requestContext, modelServices)
                .flatMap(modelMethod -> findMethodToServiceAssociation(modelServices, modelMethod)
                        .map(modelService -> new ApiServiceWithMethod(modelService, modelMethod)));
    }

    public static Optional<ModelMethod> findApiServiceFromMethod(ResourceMethodInvoker resourceMethod, ModelServices modelServices)
    {
        return findApiService(resourceMethod, modelServices);
    }

    static Optional<ResourceMethodInvoker> findApiResourceMethod(ContainerRequestContext requestContext)
    {
        if (requestContext instanceof NettyContainerRequestContext nettyContext) {
            ResourceMethodInvoker invoker = nettyContext.getMatchedInvoker();
            if (invoker != null && hasApiServiceAnnotation(invoker.getResourceInstance().getClass())) {
                return Optional.of(invoker);
            }
        }
        return Optional.empty();
    }

    private static boolean hasApiServiceAnnotation(Class<?> clazz)
    {
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current.getDeclaredAnnotation(ApiService.class) != null) {
                return true;
            }
        }
        return false;
    }

    private static Optional<ModelService> findMethodToServiceAssociation(ModelServices modelServices, ModelMethod modelMethod)
    {
        return methodToServiceMap.computeIfAbsent(modelMethod, method -> modelServices.services().stream()
                .filter(modelService -> modelService.methods().contains(method)).findFirst());
    }

    private static Optional<ModelMethod> findApiService(ResourceMethodInvoker resourceMethod, ModelServices modelServices)
    {
        Method handlingMethod = resourceMethod.getMethod();

        return cache.computeIfAbsent(handlingMethod, _ -> modelServices.services()
                .stream()
                .flatMap(modelService -> findApiService(handlingMethod, modelService).stream())
                .findFirst());
    }

    private static Optional<ModelMethod> findApiService(Method handlingMethod, ModelService modelService)
    {
        return modelService.methods()
                .stream()
                .filter(modelMethod -> matchesMethod(modelMethod.method(), handlingMethod))
                .findFirst();
    }

    private static boolean matchesMethod(Method declared, Method handling)
    {
        return declared.equals(handling)
                || (declared.getName().equals(handling.getName())
                && declared.getDeclaringClass().isAssignableFrom(handling.getDeclaringClass())
                && Arrays.equals(declared.getParameterTypes(), handling.getParameterTypes()));
    }

    public record ApiServiceWithMethod(ModelService service, ModelMethod method)
    {
        public ApiServiceWithMethod
        {
            requireNonNull(service, "service is null");
            requireNonNull(method, "method is null");
        }
    }
}
