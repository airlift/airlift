package io.airlift.jaxrs.netty;

import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.routing.JaxrsContextRegistry;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.log.Logger;
import jakarta.ws.rs.core.Response;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.findMappedExceptionResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.mapException;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.runRequestFilters;

/**
 * Shared pre-matching filter, routing, post-matching filter, invocation, and exception-mapping
 * pipeline used by both {@link NettyJaxrsHandler} and {@link InMemoryJaxrsDispatcher}.
 */
final class JaxrsDispatchPipeline
{
    sealed interface PreMatchResult
            permits PreMatchAborted,
                    PreMatchFailed,
                    PreMatchMatched,
                    PreMatchNotMatched {}

    record PreMatchAborted(Response response)
            implements PreMatchResult {}

    record PreMatchFailed(Throwable failure)
            implements PreMatchResult {}

    record PreMatchMatched(Matched matched, URI effectiveUri, String matchPath)
            implements PreMatchResult {}

    record PreMatchNotMatched(RouteMatch routeMatch)
            implements PreMatchResult {}

    private JaxrsDispatchPipeline() {}

    static PreMatchResult runPreMatchAndRoute(
            ProviderRegistry providers,
            JaxrsRouter router,
            NettyContainerRequestContext requestContext,
            Function<URI, String> matchPathExtractor)
    {
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            boolean preMatchAborted;
            try {
                preMatchAborted = runRequestFilters(providers.getPreMatchingRequestFilters(), requestContext);
            }
            catch (Throwable t) {
                return new PreMatchFailed(t);
            }
            if (preMatchAborted) {
                return new PreMatchAborted(requestContext.getAbortedResponse());
            }

            URI effectiveUri;
            String matchPath;
            RouteMatch routeMatch;
            try {
                effectiveUri = requestContext.getUriInfo().getRequestUri();
                matchPath = matchPathExtractor.apply(effectiveUri);
                routeMatch = router.match(
                        requestContext.getMethod(),
                        matchPath,
                        requestContext.getNettyHttpHeaders().getMediaType(),
                        requestContext.getNettyHttpHeaders().getAcceptableMediaTypes(),
                        requestContext.hasEntity());
            }
            catch (RuntimeException e) {
                return new PreMatchFailed(e);
            }

            if (routeMatch instanceof Matched matched) {
                ResourceMethodInvoker invoker = matched.invoker();
                requestContext.setMatchedInvoker(invoker);
                requestContext.applyRouteMatch(
                        matched.pathParams(),
                        invoker.getPathTemplate().getTemplate(),
                        invoker.getResourceInstance());
                return new PreMatchMatched(matched, effectiveUri, matchPath);
            }
            return new PreMatchNotMatched(routeMatch);
        }
    }

    static Optional<Response> runPostMatchFilters(
            ProviderRegistry providers,
            NettyContainerRequestContext requestContext,
            ResourceMethodInvoker invoker)
            throws Throwable
    {
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            if (runRequestFilters(invoker.getRequestFilters(), requestContext)) {
                return Optional.of(requestContext.getAbortedResponse());
            }
            return Optional.empty();
        }
    }

    static Object invokeResource(
            ProviderRegistry providers,
            NettyContainerRequestContext requestContext,
            ResourceMethodInvoker invoker,
            Map<String, String> pathParams,
            RequestCancellation cancellation,
            NettyAsyncResponse asyncResponse)
            throws Throwable
    {
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            return invoker.invoke(requestContext, pathParams, cancellation, asyncResponse);
        }
    }

    static Response mapExceptionWithContext(
            ProviderRegistry providers,
            NettyContainerRequestContext requestContext,
            Throwable throwable,
            boolean showStackTrace,
            Logger log)
    {
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            return mapException(providers, throwable, showStackTrace, log);
        }
    }

    static Optional<Response> findMappedExceptionWithContext(
            ProviderRegistry providers,
            NettyContainerRequestContext requestContext,
            Throwable throwable)
    {
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            return findMappedExceptionResponse(providers, throwable);
        }
    }
}
