package io.airlift.api.binding;

import io.airlift.api.ApiCancellation;
import io.airlift.jaxrs.netty.routing.CustomParameterProvider;
import io.airlift.jaxrs.netty.routing.ParameterExtractor;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;

import java.lang.reflect.Parameter;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Injects @Context ApiCancellation from the request cancellation attribute.
 */
class ApiCancellationValueParamProvider
        implements CustomParameterProvider
{
    static final String REQUEST_CANCELLATION_ATTRIBUTE = "io.airlift.request-cancellation";

    @Override
    public Optional<ParameterExtractor> resolve(Parameter parameter)
    {
        if (parameter.isAnnotationPresent(Context.class) && ApiCancellation.class.equals(parameter.getType())) {
            return Optional.of((requestContext, _, _, _) -> getOrCreate(requestContext));
        }
        return Optional.empty();
    }

    private static ApiCancellation getOrCreate(ContainerRequestContext request)
    {
        Object value = request.getProperty(REQUEST_CANCELLATION_ATTRIBUTE);
        if (value == null) {
            return RequestApiCancellation.empty();
        }
        if (!(value instanceof CompletableFuture<?> cancellation)) {
            throw new IllegalStateException("Expected CompletableFuture in request attribute: " + REQUEST_CANCELLATION_ATTRIBUTE);
        }
        return new RequestApiCancellation(cancellation);
    }
}
