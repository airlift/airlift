package io.airlift.jaxrs.tracing;

import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.semconv.CodeAttributes;
import io.opentelemetry.semconv.HttpAttributes;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class TestTracingFilter
{
    @Test
    public void testRoute()
    {
        // matched templates arrive in reverse matching order, most recently matched first
        assertThat(TracingFilter.route(List.of())).isEmpty();
        assertThat(TracingFilter.route(List.of("/"))).isEmpty();
        assertThat(TracingFilter.route(List.of("/{id}", "/v1/service/"))).isEqualTo("/v1/service/{id}");
        assertThat(TracingFilter.route(List.of("details", "/{id}", "/v1/service"))).isEqualTo("/v1/service/{id}/details");
    }

    @Test
    public void testSpanUpdated()
    {
        NettyUriInfo uriInfo = new NettyUriInfo(
                URI.create("http://testing/"),
                "/v1/service/42",
                null,
                Map.of("id", "42"),
                "/v1/service/{id}",
                new Object());
        NettyContainerRequestContext request = new NettyContainerRequestContext(
                "GET",
                uriInfo,
                new NettyHttpHeaders(new DefaultHttpHeaders()),
                Unpooled.EMPTY_BUFFER,
                new NettySecurityContext(false));
        TestingSpan span = new TestingSpan(true);
        request.setProperty(TracingFilter.REQUEST_SPAN, span);

        new TracingFilter("TestingResource", "testingMethod").filter(request);

        assertThat(span.name).isEqualTo("GET /v1/service/{id}");
        assertThat(span.attributes)
                .containsEntry(HttpAttributes.HTTP_ROUTE, "/v1/service/{id}")
                .containsEntry(CodeAttributes.CODE_FUNCTION_NAME, "TestingResource.testingMethod");
    }

    @Test
    public void testNonRecordingSpanIgnored()
    {
        ContainerRequestContext request = createRequestWithoutUriInfo();
        TestingSpan span = new TestingSpan(false);
        request.setProperty(TracingFilter.REQUEST_SPAN, span);

        new TracingFilter("TestingResource", "testingMethod").filter(request);

        assertThat(span.name).isNull();
        assertThat(span.attributes).isEmpty();
    }

    @Test
    public void testMissingSpanIgnored()
    {
        // Does not throw if Span isn't passed
        new TracingFilter("TestingResource", "testingMethod").filter(createRequestWithoutUriInfo());
    }

    // fails if the filter tries to compute the route
    private static ContainerRequestContext createRequestWithoutUriInfo()
    {
        Map<String, Object> properties = new HashMap<>();
        return (ContainerRequestContext) Proxy.newProxyInstance(
                TestTracingFilter.class.getClassLoader(),
                new Class<?>[] {ContainerRequestContext.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getProperty" -> properties.get((String) args[0]);
                    case "setProperty" -> {
                        properties.put((String) args[0], args[1]);
                        yield null;
                    }
                    case "getMethod" -> "GET";
                    case "getUriInfo" -> throw new AssertionError("route should not be computed");
                    default -> null;
                });
    }

    private static class TestingSpan
            implements Span
    {
        private final boolean recording;
        private String name;
        private final Map<AttributeKey<?>, Object> attributes = new HashMap<>();

        TestingSpan(boolean recording)
        {
            this.recording = recording;
        }

        @Override
        public <T> Span setAttribute(AttributeKey<T> key, T value)
        {
            attributes.put(key, value);
            return this;
        }

        @Override
        public Span addEvent(String name, Attributes attributes)
        {
            return this;
        }

        @Override
        public Span addEvent(String name, Attributes attributes, long timestamp, TimeUnit unit)
        {
            return this;
        }

        @Override
        public Span setStatus(StatusCode statusCode, String description)
        {
            return this;
        }

        @Override
        public Span recordException(Throwable exception, Attributes additionalAttributes)
        {
            return this;
        }

        @Override
        public Span updateName(String name)
        {
            this.name = name;
            return this;
        }

        @Override
        public void end() {}

        @Override
        public void end(long timestamp, TimeUnit unit) {}

        @Override
        public SpanContext getSpanContext()
        {
            return SpanContext.getInvalid();
        }

        @Override
        public boolean isRecording()
        {
            return recording;
        }
    }
}
