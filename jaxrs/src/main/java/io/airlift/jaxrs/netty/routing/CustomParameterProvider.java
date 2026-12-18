package io.airlift.jaxrs.netty.routing;

import java.lang.reflect.Parameter;
import java.util.Optional;

/**
 * Startup-compiled custom parameter resolver for binding non-standard JAX-RS
 * resource method parameter types.
 */
@FunctionalInterface
public interface CustomParameterProvider
{
    Optional<ParameterExtractor> resolve(Parameter parameter);
}
