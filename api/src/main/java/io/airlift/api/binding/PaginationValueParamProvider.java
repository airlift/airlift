package io.airlift.api.binding;

import io.airlift.api.ApiPagination;
import io.airlift.jaxrs.netty.routing.CustomParameterProvider;
import io.airlift.jaxrs.netty.routing.ParameterExtractor;

import java.lang.reflect.Parameter;
import java.util.Optional;

import static io.airlift.api.internals.Mappers.buildPagination;

class PaginationValueParamProvider
        implements CustomParameterProvider
{
    @Override
    public Optional<ParameterExtractor> resolve(Parameter parameter)
    {
        if (ApiPagination.class.isAssignableFrom(parameter.getType())) {
            return Optional.of((requestContext, _, _, _) -> buildPagination(requestContext.getUriInfo()));
        }
        return Optional.empty();
    }
}
