package io.airlift.jaxrs;

import io.airlift.jaxrs.spi.JaxrsMatchedMethodProvider;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.model.ResourceMethod;

import java.lang.reflect.Method;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

public record JaxrsMatchedMethod(Class<?> resourceClass, Method handlingMethod)
{
    public JaxrsMatchedMethod
    {
        requireNonNull(resourceClass, "resourceClass is null");
        requireNonNull(handlingMethod, "handlingMethod is null");
    }

    public static Optional<JaxrsMatchedMethod> find(ContainerRequestContext requestContext)
    {
        if (requestContext instanceof JaxrsMatchedMethodProvider provider) {
            return provider.getMatchedMethod();
        }
        if (requestContext instanceof ContainerRequest containerRequest) {
            ResourceMethod resourceMethod = containerRequest.getUriInfo().getMatchedResourceMethod();
            if (resourceMethod != null && resourceMethod.getInvocable() != null) {
                return Optional.of(new JaxrsMatchedMethod(
                        resourceMethod.getInvocable().getHandler().getHandlerClass(),
                        resourceMethod.getInvocable().getHandlingMethod()));
            }
        }
        return Optional.empty();
    }
}
