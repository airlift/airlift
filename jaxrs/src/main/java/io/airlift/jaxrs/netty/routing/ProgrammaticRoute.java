package io.airlift.jaxrs.netty.routing;

import jakarta.ws.rs.core.MediaType;

import java.lang.reflect.Method;
import java.util.List;

import static java.util.Objects.requireNonNull;

/**
 * Programmatic JAX-RS route definition for registering resource methods
 * without {@code @Path} or HTTP method annotations (for example in {@code io.airlift.api}).
 */
public record ProgrammaticRoute(
        String path,
        String httpMethod,
        Object resourceInstance,
        Method method,
        List<MediaType> consumes,
        List<MediaType> produces,
        boolean nonBlocking,
        boolean managedAsync)
{
    public ProgrammaticRoute(
            String path,
            String httpMethod,
            Object resourceInstance,
            Method method,
            List<MediaType> consumes,
            List<MediaType> produces,
            boolean nonBlocking)
    {
        this(path, httpMethod, resourceInstance, method, consumes, produces, nonBlocking, false);
    }

    public ProgrammaticRoute
    {
        requireNonNull(path, "path is null");
        requireNonNull(httpMethod, "httpMethod is null");
        requireNonNull(resourceInstance, "resourceInstance is null");
        requireNonNull(method, "method is null");
        consumes = List.copyOf(consumes);
        produces = List.copyOf(produces);
    }

    public static Builder builder(String path, String httpMethod, Object resourceInstance, Method method)
    {
        return new Builder(path, httpMethod, resourceInstance, method);
    }

    public static final class Builder
    {
        private final String path;
        private final String httpMethod;
        private final Object resourceInstance;
        private final Method method;
        private List<MediaType> consumes = List.of();
        private List<MediaType> produces = List.of();
        private boolean nonBlocking;
        private boolean managedAsync;

        private Builder(String path, String httpMethod, Object resourceInstance, Method method)
        {
            this.path = path;
            this.httpMethod = httpMethod;
            this.resourceInstance = resourceInstance;
            this.method = method;
        }

        public Builder consumes(MediaType... mediaTypes)
        {
            this.consumes = List.of(mediaTypes);
            return this;
        }

        public Builder consumes(List<MediaType> mediaTypes)
        {
            this.consumes = List.copyOf(mediaTypes);
            return this;
        }

        public Builder produces(MediaType... mediaTypes)
        {
            this.produces = List.of(mediaTypes);
            return this;
        }

        public Builder produces(List<MediaType> mediaTypes)
        {
            this.produces = List.copyOf(mediaTypes);
            return this;
        }

        public Builder nonBlocking(boolean nonBlocking)
        {
            this.nonBlocking = nonBlocking;
            return this;
        }

        public Builder managedAsync(boolean managedAsync)
        {
            this.managedAsync = managedAsync;
            return this;
        }

        public ProgrammaticRoute build()
        {
            return new ProgrammaticRoute(path, httpMethod, resourceInstance, method, consumes, produces, nonBlocking, managedAsync);
        }
    }
}
