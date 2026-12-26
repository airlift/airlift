package io.airlift.api.binding;

import io.airlift.api.ApiPagination;
import io.airlift.jaxrs.CustomParameterProvider;

import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Optional;

import static io.airlift.api.internals.Mappers.buildPagination;

class PaginationValueParamProvider
        implements CustomParameterProvider
{
    @Override
    public boolean supports(Class<?> rawType, Type genericType, Annotation[] annotations)
    {
        return ApiPagination.class.isAssignableFrom(rawType);
    }

    @Override
    public Optional<CustomParameterExtractor> resolve(Parameter parameter)
    {
        if (ApiPagination.class.isAssignableFrom(parameter.getType())) {
            return Optional.of(requestContext -> buildPagination(requestContext.getUriInfo()));
        }
        return Optional.empty();
    }
}
