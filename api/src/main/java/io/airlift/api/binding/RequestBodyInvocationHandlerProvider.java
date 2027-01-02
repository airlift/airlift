package io.airlift.api.binding;

import io.airlift.api.model.ModelMethod;
import io.airlift.api.model.ModelService;
import org.glassfish.jersey.server.model.Invocable;
import org.glassfish.jersey.server.spi.internal.ResourceMethodInvocationHandlerProvider;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static io.airlift.api.builders.MethodBuilder.isRequestBodyParameter;
import static io.airlift.api.responses.ApiException.badRequest;
import static java.util.function.Function.identity;

/**
 * Rejects a missing request body of an API Builder method with 400. A missing body reaches the
 * method as null or an empty Optional by several paths, depending on headers and the body reader,
 * so the check runs when the method is invoked. Jersey offers this hook only through an SPI in
 * its internal package.
 */
class RequestBodyInvocationHandlerProvider
        implements ResourceMethodInvocationHandlerProvider
{
    private final Map<Method, Integer> requestBodyIndexes;

    RequestBodyInvocationHandlerProvider(Set<ModelService> services)
    {
        requestBodyIndexes = services.stream()
                .flatMap(service -> service.methods().stream())
                .filter(modelMethod -> modelMethod.requestBody().isPresent())
                .map(ModelMethod::method)
                .distinct()
                .collect(toImmutableMap(identity(), RequestBodyInvocationHandlerProvider::requestBodyIndex));
    }

    @Override
    public InvocationHandler create(Invocable invocable)
    {
        Integer requestBodyIndex = requestBodyIndexes.get(invocable.getDefinitionMethod());
        if (requestBodyIndex == null) {
            return null;
        }

        return (resource, invokedMethod, arguments) -> {
            Object requestBody = arguments[requestBodyIndex];
            if ((requestBody == null) || ((requestBody instanceof Optional<?> optional) && optional.isEmpty())) {
                // Jersey unwraps InvocationTargetException and maps its cause
                throw new InvocationTargetException(badRequest("Missing request body"));
            }
            return invokedMethod.invoke(resource, arguments);
        };
    }

    private static int requestBodyIndex(Method method)
    {
        Parameter[] parameters = method.getParameters();
        List<Integer> requestBodyIndexes = IntStream.range(0, parameters.length)
                .filter(index -> isRequestBodyParameter(parameters[index]))
                .boxed()
                .collect(toImmutableList());
        checkState(requestBodyIndexes.size() == 1, "Method %s must have exactly one request body parameter, found %s", method, requestBodyIndexes.size());
        return requestBodyIndexes.getFirst();
    }
}
