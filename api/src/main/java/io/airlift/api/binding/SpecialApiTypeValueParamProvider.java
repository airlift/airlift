package io.airlift.api.binding;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multimap;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Sets;
import com.google.inject.Inject;
import io.airlift.api.ApiFilter;
import io.airlift.api.ApiFilterList;
import io.airlift.api.ApiHeader;
import io.airlift.api.ApiId;
import io.airlift.api.ApiIdLookup;
import io.airlift.api.ApiIdSupportsLookup;
import io.airlift.api.ApiModifier;
import io.airlift.api.ApiMultiPart;
import io.airlift.api.ApiOrderBy;
import io.airlift.api.ApiParameter;
import io.airlift.api.ApiResponseHeaders;
import io.airlift.api.ApiValidateOnly;
import io.airlift.jaxrs.CustomParameterProvider;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import tools.jackson.databind.json.JsonMapper;

import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static io.airlift.api.ApiOrderBy.ORDER_BY_PARAMETER_NAME;
import static io.airlift.api.internals.Mappers.buildFilter;
import static io.airlift.api.internals.Mappers.buildFilterList;
import static io.airlift.api.internals.Mappers.buildHeader;
import static io.airlift.api.internals.Mappers.buildHeaderName;
import static io.airlift.api.internals.Mappers.buildModifier;
import static io.airlift.api.internals.Mappers.buildOrderBy;
import static io.airlift.api.internals.Mappers.buildResourceId;
import static io.airlift.api.internals.Mappers.buildValidateOnly;
import static io.airlift.api.internals.Mappers.resourceFromPossibleId;
import static io.airlift.api.responses.ApiException.badRequest;
import static io.airlift.api.responses.ApiException.internalError;
import static io.airlift.api.responses.ApiException.notFound;
import static java.util.Objects.requireNonNull;

class SpecialApiTypeValueParamProvider
        implements CustomParameterProvider
{
    private final Map<Class<? extends ApiId<?, ?>>, ApiIdLookup<? extends ApiId<?, ?>>> idLookups;
    private final JsonMapper jsonMapper;

    @Inject
    SpecialApiTypeValueParamProvider(Map<Class<? extends ApiId<?, ?>>, ApiIdLookup<? extends ApiId<?, ?>>> idLookups, JsonMapper jsonMapper)
    {
        this.idLookups = ImmutableMap.copyOf(idLookups);
        this.jsonMapper = requireNonNull(jsonMapper, "jsonMapper is null");
    }

    @Override
    public boolean supports(Class<?> rawType, Type genericType, Annotation[] annotations)
    {
        return ApiValidateOnly.class.isAssignableFrom(rawType)
                || ApiFilter.class.isAssignableFrom(rawType)
                || ApiFilterList.class.isAssignableFrom(rawType)
                || ApiOrderBy.class.isAssignableFrom(rawType)
                || ApiHeader.class.isAssignableFrom(rawType)
                || ApiModifier.class.isAssignableFrom(rawType)
                || ApiId.class.isAssignableFrom(rawType)
                || ApiMultiPart.class.isAssignableFrom(rawType)
                || ApiResponseHeaders.class.isAssignableFrom(rawType);
    }

    @Override
    public Optional<CustomParameterExtractor> resolve(Parameter parameter)
    {
        Class<?> rawType = parameter.getType();
        if (ApiValidateOnly.class.isAssignableFrom(rawType)) {
            return Optional.of(requestContext -> buildValidateOnly(requestContext.getUriInfo()));
        }
        if (ApiFilter.class.isAssignableFrom(rawType)) {
            String name = parameter.getName();
            return Optional.of(requestContext -> buildFilter(requestContext.getUriInfo(), name));
        }
        if (ApiFilterList.class.isAssignableFrom(rawType)) {
            String name = parameter.getName();
            return Optional.of(requestContext -> buildFilterList(requestContext.getUriInfo(), name));
        }
        if (ApiOrderBy.class.isAssignableFrom(rawType)) {
            return Optional.of(requestContext -> validate(parameter, buildOrderBy(requestContext.getUriInfo())));
        }
        if (ApiHeader.class.isAssignableFrom(rawType)) {
            ApiParameter apiParameter = requireNonNull(parameter.getAnnotation(ApiParameter.class), "ApiParameter is missing");
            String headerName = apiParameter.name().isEmpty() ? buildHeaderName(parameter.getName()) : apiParameter.name();
            return Optional.of(requestContext -> buildHeader((HttpHeaders) requestContext, headerName));
        }
        if (ApiModifier.class.isAssignableFrom(rawType)) {
            String name = parameter.getName();
            return Optional.of(requestContext -> buildModifier(requestContext.getUriInfo(), name));
        }
        if (ApiId.class.isAssignableFrom(rawType)) {
            String resourceId = buildResourceId(resourceFromPossibleId(parameter.getParameterizedType()));
            ApiParameter apiParameter = parameter.getAnnotation(ApiParameter.class);
            return Optional.of(requestContext -> readId(requestContext, resourceId, rawType, apiParameter));
        }
        if (ApiMultiPart.class.isAssignableFrom(rawType)) {
            MultiPartReader reader = new MultiPartReader(parameter.getParameterizedType(), jsonMapper);
            return Optional.of(reader::apply);
        }
        if (ApiResponseHeaders.class.isAssignableFrom(rawType)) {
            return Optional.of(this::responseHeaders);
        }
        return Optional.empty();
    }

    private ApiResponseHeaders responseHeaders(ContainerRequestContext containerRequest)
    {
        ApiResponseHeaders existingResponseHeaders = (ApiResponseHeaders) containerRequest.getProperty(ApiResponseHeaders.class.getName());
        if (existingResponseHeaders != null) {
            return existingResponseHeaders;
        }

        Multimap<String, String> multimap = Multimaps.newMultimap(new LinkedHashMap<>(), ArrayList::new);
        ApiResponseHeaders responseHeaders = () -> multimap;
        containerRequest.setProperty(ApiResponseHeaders.class.getName(), responseHeaders);
        return responseHeaders;
    }

    private ApiOrderBy validate(Parameter parameter, ApiOrderBy orderBy)
    {
        ApiParameter apiParameter = requireNonNull(parameter.getAnnotation(ApiParameter.class), "ApiParameter is missing");

        Set<String> orderByValues = orderBy.orderings().stream().map(ApiOrderBy.Ordering::field).collect(toImmutableSet());
        Set<String> allowedValues = ImmutableSet.copyOf(apiParameter.allowedValues());

        Set<String> illegalValues = Sets.difference(orderByValues, allowedValues);
        if (!illegalValues.isEmpty()) {
            throw badRequest("Invalid %s: %s".formatted(ORDER_BY_PARAMETER_NAME, String.join(", ", illegalValues)));
        }

        return orderBy;
    }

    private Object readId(ContainerRequestContext containerRequest, String resourceId, Class<?> rawType, ApiParameter apiParameter)
    {
        String value = getParameterValue(containerRequest, resourceId, apiParameter, true);

        if (ApiId.class.isAssignableFrom(rawType)) {
            ApiIdLookup<? extends ApiId<?, ?>> idLookup = idLookups.get(rawType);
            if (idLookup != null) {
                ApiIdSupportsLookup supportsIdLookup = rawType.getAnnotation(ApiIdSupportsLookup.class);
                if (supportsIdLookup == null) {
                    // should never get here - ApiModule binding should have validated this
                    throw internalError("Internal error at readId");
                }

                String rawValue = getParameterValue(containerRequest, resourceId, apiParameter, false);
                String lookupPrefix = supportsIdLookup.value() + ApiIdSupportsLookup.LOOKUP_SEPARATOR;

                // check must be on the raw value to allow for the lookup prefix to be used (encoded) as a regular ID value
                // also check the decoded value as an added safety. The lookup prefix should _not_ be encoded.
                if (rawValue.startsWith(lookupPrefix) && value.startsWith(lookupPrefix)) {
                    // raw value starts with annotation's prefix value - apply the builder on the decoded value sans the prefix
                    String adjustedValue = value.substring(lookupPrefix.length());
                    return idLookup.lookup(containerRequest.getRequest(), adjustedValue)
                            .orElseThrow(() -> notFound("%s not found: %s".formatted(rawType.getSimpleName(), value), ImmutableList.of(rawType.getSimpleName())));
                }
            }

            try {
                return rawType.getConstructor(String.class).newInstance(value);
            }
            catch (Exception e) {
                throw badRequest("BadId: %s = %s".formatted(rawType.getSimpleName(), value));
            }
        }

        return value;
    }

    private static String getParameterValue(ContainerRequestContext containerRequest, String resourceId, ApiParameter apiParameter, boolean decode)
    {
        return (apiParameter.allowedValues().length == 1) ? apiParameter.allowedValues()[0] : containerRequest.getUriInfo().getPathParameters(decode).getFirst(resourceId);
    }
}
