package io.airlift.api.binding;

import io.airlift.api.ApiCancellation;
import io.airlift.http.server.HttpRequest;
import io.airlift.jaxrs.CustomParameterProvider;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;

import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Injects @Context ApiCancellation from the request cancellation attribute.
 */
class ApiCancellationValueParamProvider
        implements CustomParameterProvider
{
    static final String REQUEST_CANCELLATION_ATTRIBUTE = HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE;

    @Override
    public boolean supports(Class<?> rawType, Type genericType, Annotation[] annotations)
    {
        if (!ApiCancellation.class.equals(rawType)) {
            return false;
        }
        for (Annotation annotation : annotations) {
            if (annotation instanceof Context) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Optional<CustomParameterExtractor> resolve(Parameter parameter)
    {
        if (parameter.isAnnotationPresent(Context.class) && ApiCancellation.class.equals(parameter.getType())) {
            return Optional.of(ApiCancellationValueParamProvider::getOrCreate);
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
