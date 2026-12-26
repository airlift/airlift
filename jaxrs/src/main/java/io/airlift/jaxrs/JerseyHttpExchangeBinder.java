package io.airlift.jaxrs;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.jetty.JettyHttpRequest;
import io.airlift.http.server.jetty.JettyHttpResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.Context;
import org.glassfish.jersey.inject.hk2.AbstractBinder;
import org.glassfish.jersey.process.internal.RequestScoped;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static io.airlift.http.server.HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE;

final class JerseyHttpExchangeBinder
        extends AbstractBinder
{
    @Override
    protected void configure()
    {
        bindFactory(HttpRequestFactory.class).to(HttpRequest.class).in(RequestScoped.class);
        bindFactory(HttpResponseFactory.class).to(HttpResponse.class).in(RequestScoped.class);
        bindFactory(RequestCancellationFactory.class).to(RequestCancellation.class).in(RequestScoped.class);
    }

    public static final class HttpRequestFactory
            implements Supplier<HttpRequest>
    {
        @Context
        private HttpServletRequest request;

        @Override
        public HttpRequest get()
        {
            return new JettyHttpRequest(request);
        }
    }

    public static final class HttpResponseFactory
            implements Supplier<HttpResponse>
    {
        @Context
        private HttpServletResponse response;

        @Override
        public HttpResponse get()
        {
            return new JettyHttpResponse(response);
        }
    }

    public static final class RequestCancellationFactory
            implements Supplier<RequestCancellation>
    {
        @Context
        private HttpServletRequest request;

        @Override
        @SuppressWarnings("unchecked")
        public RequestCancellation get()
        {
            Object attr = request.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE);
            if (attr instanceof CompletableFuture<?> future) {
                return new RequestCancellation((CompletableFuture<Void>) future);
            }
            return new RequestCancellation(new CompletableFuture<>());
        }
    }
}
