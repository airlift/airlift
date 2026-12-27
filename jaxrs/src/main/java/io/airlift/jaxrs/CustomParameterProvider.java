package io.airlift.jaxrs;

import jakarta.ws.rs.container.ContainerRequestContext;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Optional;

/**
 * Startup-compiled custom parameter resolver for binding non-standard JAX-RS
 * resource method parameter types on both Netty and Jersey backends.
 */
public interface CustomParameterProvider
{
    @FunctionalInterface
    interface CustomParameterExtractor
    {
        Object extract(ContainerRequestContext requestContext)
                throws IOException;
    }

    boolean supports(Class<?> rawType, Type genericType, Annotation[] annotations);

    Optional<CustomParameterExtractor> resolve(Parameter parameter);
}
