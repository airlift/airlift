package io.airlift.http.server.tracing;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.ServerFeature;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeInfo;
import io.airlift.node.testing.TestingNodeModule;
import io.airlift.opentelemetry.OpenTelemetryModule;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import jakarta.servlet.Servlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.annotation.Retention;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.tracing.Tracing.noopTracer;
import static io.opentelemetry.api.OpenTelemetry.noop;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.assertj.core.api.Assertions.assertThat;

public class TestTracingServletFilter
{
    static {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
        logging.setLevel("org.eclipse.jetty", Level.ERROR);
    }

    private static final String TRACE_ID = "0123456789abcdef0123456789abcdef";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-0123456789abcdef-01";
    public static final HeaderName TRACEPARENT_HEADER = HeaderName.of("traceparent");

    @Test
    public void testNoopTelemetrySkipsTracing()
            throws Exception
    {
        SpanCapturingServlet servlet = new SpanCapturingServlet();
        TracingServletFilter filter = new TracingServletFilter(noop(), noopTracer());
        TestingHttpServer server = createServer(servlet, filter);
        try {
            server.start();
            try (HttpClient client = new JettyHttpClient(new HttpClientConfig())) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        .build();
                int statusCode = client.execute(request, createStatusResponseHandler()).getStatusCode();
                assertThat(statusCode).isEqualTo(SC_OK);
            }
            assertThat(servlet.span).isNull();
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testPropagatingTelemetryTraces()
            throws Exception
    {
        SpanCapturingServlet servlet = new SpanCapturingServlet();
        TracingServletFilter filter = new TracingServletFilter(
                OpenTelemetry.propagating(ContextPropagators.create(W3CTraceContextPropagator.getInstance())),
                noopTracer());
        TestingHttpServer server = createServer(servlet, filter);
        try {
            server.start();
            try (HttpClient client = new JettyHttpClient(new HttpClientConfig())) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        .addHeader(TRACEPARENT_HEADER, TRACEPARENT)
                        .build();
                int statusCode = client.execute(request, createStatusResponseHandler()).getStatusCode();
                assertThat(statusCode).isEqualTo(SC_OK);
            }
            // the noop tracer propagates the extracted parent context, so the span must
            // carry the trace id from the incoming traceparent header
            assertThat(servlet.span).isInstanceOf(Span.class);
            assertThat(((Span) servlet.span).getSpanContext().getTraceId()).isEqualTo(TRACE_ID);
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testTestingHttpServerModuleWithoutTelemetrySkipsTracing()
    {
        SpanCapturingServlet servlet = new SpanCapturingServlet();
        withTestingServer(
                List.of(
                        new TestingHttpServerModule("testing"),
                        binder -> binder.bind(Servlet.class).toInstance(servlet)),
                (injector, client) -> {
                    URI baseUrl = injector.getInstance(TestingHttpServer.class).getBaseUrl();
                    Request request = prepareGet()
                            .setUri(baseUrl)
                            .addHeader(TRACEPARENT_HEADER, TRACEPARENT)
                            .build();
                    assertThat(client.execute(request, createStatusResponseHandler()).getStatusCode()).isEqualTo(SC_OK);
                    assertThat(servlet.span).isNull();
                });
    }

    @Test
    public void testTestingHttpServerModuleWithOpenTelemetryModule()
    {
        @SuppressWarnings("resource")
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SpanCapturingServlet servlet = new SpanCapturingServlet();

        withTestingServer(
                Map.of("otel.tracing.baggage.allowed-keys", "orderId"),
                List.of(
                        new TestingHttpServerModule("testing"),
                        new OpenTelemetryModule("testing-service", "1.0"),
                        binder -> {
                            newSetBinder(binder, SpanProcessor.class).addBinding()
                                    .toInstance(SimpleSpanProcessor.create(spanExporter));
                            binder.bind(Servlet.class).toInstance(servlet);
                        }),
                (injector, client) -> {
                    URI baseUrl = injector.getInstance(TestingHttpServer.class).getBaseUrl();
                    Request request = prepareGet()
                            .setUri(baseUrl)
                            .addHeader(TRACEPARENT_HEADER, TRACEPARENT)
                            .addHeader(HeaderName.of("baggage"), "orderId=42")
                            .build();
                    assertThat(client.execute(request, createStatusResponseHandler()).getStatusCode()).isEqualTo(SC_OK);
                    assertThat(servlet.span).isInstanceOf(Span.class);
                    assertThat(((Span) servlet.span).getSpanContext().getTraceId()).isEqualTo(TRACE_ID);
                    assertThat(servlet.orderId).isEqualTo("42");

                    assertThat(spanExporter.getFinishedSpanItems())
                            .singleElement()
                            .satisfies(span -> {
                                assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
                                assertThat(span.getAttributes().get(AttributeKey.stringKey("baggage.orderId"))).isEqualTo("42");
                            });
                });
    }

    @Test
    public void testQualifiedTestingHttpServerModuleWithOpenTelemetryModule()
    {
        @SuppressWarnings("resource")
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SpanCapturingServlet servlet = new SpanCapturingServlet();

        withTestingServer(
                List.of(
                        new TestingHttpServerModule("testing", 0, QualifiedServer.class, "qualified"),
                        new OpenTelemetryModule("testing-service", "1.0"),
                        binder -> {
                            newSetBinder(binder, SpanProcessor.class).addBinding()
                                    .toInstance(SimpleSpanProcessor.create(spanExporter));
                            binder.bind(Key.get(Servlet.class, QualifiedServer.class)).toInstance(servlet);
                        }),
                (injector, client) -> {
                    URI baseUrl = injector.getInstance(Key.get(TestingHttpServer.class, QualifiedServer.class)).getBaseUrl();
                    Request request = prepareGet()
                            .setUri(baseUrl)
                            .addHeader(TRACEPARENT_HEADER, TRACEPARENT)
                            .build();
                    assertThat(client.execute(request, createStatusResponseHandler()).getStatusCode()).isEqualTo(SC_OK);
                    assertThat(spanExporter.getFinishedSpanItems())
                            .singleElement()
                            .extracting(SpanData::getTraceId)
                            .isEqualTo(TRACE_ID);
                });
    }

    @Test
    public void testTestingHttpServerModuleWithOnlyOpenTelemetryBound()
    {
        SpanCapturingServlet servlet = new SpanCapturingServlet();
        OpenTelemetry openTelemetry = OpenTelemetry.propagating(ContextPropagators.create(W3CTraceContextPropagator.getInstance()));

        withTestingServer(
                List.of(
                        new TestingHttpServerModule("testing"),
                        binder -> {
                            binder.bind(OpenTelemetry.class).toInstance(openTelemetry);
                            binder.bind(Servlet.class).toInstance(servlet);
                        }),
                (injector, client) -> {
                    URI baseUrl = injector.getInstance(TestingHttpServer.class).getBaseUrl();
                    Request request = prepareGet()
                            .setUri(baseUrl)
                            .addHeader(TRACEPARENT_HEADER, TRACEPARENT)
                            .build();
                    assertThat(client.execute(request, createStatusResponseHandler()).getStatusCode()).isEqualTo(SC_OK);
                    assertThat(servlet.span).isInstanceOf(Span.class);
                    assertThat(((Span) servlet.span).getSpanContext().getTraceId()).isEqualTo(TRACE_ID);
                });
    }

    @Test
    public void testTestingHttpServerModuleWithOnlyTracerBound()
    {
        @SuppressWarnings("resource")
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SpanCapturingServlet servlet = new SpanCapturingServlet();

        try (SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                .build()) {
            withTestingServer(
                    List.of(
                            new TestingHttpServerModule("testing"),
                            binder -> {
                                binder.bind(Tracer.class).toInstance(tracerProvider.get("testing"));
                                binder.bind(Servlet.class).toInstance(servlet);
                            }),
                    (injector, client) -> {
                        URI baseUrl = injector.getInstance(TestingHttpServer.class).getBaseUrl();
                        Request request = prepareGet()
                                .setUri(baseUrl)
                                .build();
                        assertThat(client.execute(request, createStatusResponseHandler()).getStatusCode()).isEqualTo(SC_OK);
                        assertThat(servlet.span).isInstanceOf(Span.class);
                        assertThat(spanExporter.getFinishedSpanItems()).singleElement();
                    });
        }
    }

    private static void withTestingServer(List<Module> modules, BiConsumer<Injector, HttpClient> test)
    {
        withTestingServer(Map.of(), modules, test);
    }

    private static void withTestingServer(Map<String, String> properties, List<Module> modules, BiConsumer<Injector, HttpClient> test)
    {
        Injector injector = new Bootstrap(ImmutableList.<Module>builder()
                .add(new TestingNodeModule())
                .addAll(modules)
                .build())
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize();
        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        try (HttpClient client = new JettyHttpClient(new HttpClientConfig())) {
            test.accept(injector, client);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    private static TestingHttpServer createServer(Servlet servlet, TracingServletFilter filter)
            throws IOException
    {
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerConfig config = new HttpServerConfig();
        HttpConfig httpConfig = new HttpConfig().setHttpPort(0);
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.of(httpConfig), Optional.empty(), nodeInfo);
        return new TestingHttpServer(
                "testing",
                httpServerInfo,
                nodeInfo,
                config,
                Optional.of(httpConfig),
                Optional.empty(),
                servlet,
                ImmutableSet.of(filter),
                ImmutableSet.of(),
                ServerFeature.builder().build(),
                ClientCertificate.NONE);
    }

    private static class SpanCapturingServlet
            extends HttpServlet
    {
        private volatile Object span;
        private volatile String orderId;

        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response)
        {
            span = request.getAttribute(TracingServletFilter.REQUEST_SPAN);
            orderId = Baggage.fromContext(Context.current()).getEntryValue("orderId");
            response.setStatus(SC_OK);
        }
    }

    @Retention(RUNTIME)
    @BindingAnnotation
    private @interface QualifiedServer {}
}
