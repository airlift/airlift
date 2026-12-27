package io.airlift.http.server.tracing;

import com.google.inject.Inject;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.semconv.ClientAttributes;
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.NetworkAttributes;
import io.opentelemetry.semconv.ServerAttributes;
import io.opentelemetry.semconv.UrlAttributes;
import io.opentelemetry.semconv.UserAgentAttributes;
import io.opentelemetry.semconv.incubating.HttpIncubatingAttributes;
import io.opentelemetry.semconv.incubating.TlsIncubatingAttributes;

import java.io.IOException;
import java.util.function.Consumer;

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.base.Strings.nullToEmpty;
import static com.google.common.net.HttpHeaders.CONTENT_LENGTH;
import static com.google.common.net.HttpHeaders.USER_AGENT;
import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

public final class TracingHttpFilter
        implements HttpFilter
{
    static final AttributeKey<Boolean> EXCEPTION_ESCAPED = AttributeKey.booleanKey("exception.escaped");
    public static final String REQUEST_SPAN = "airlift.trace-span";
    private static final String BAGGAGE_ATTRIBUTE_PREFIX = "baggage.";

    private final TextMapPropagator propagator;
    private final Tracer tracer;
    private final boolean tracingDisabled;

    @Inject
    public TracingHttpFilter(OpenTelemetry openTelemetry, Tracer tracer)
    {
        this.propagator = openTelemetry.getPropagators().getTextMapPropagator();
        this.tracer = requireNonNull(tracer, "tracer is null");
        this.tracingDisabled = tracer == TracerProvider.noop().get("noop") && propagator.fields().isEmpty();
    }

    public boolean isTracingDisabled()
    {
        return tracingDisabled;
    }

    public static void updateRequestSpan(HttpRequest request, Consumer<Span> spanConsumer)
    {
        if (request.getAttribute(REQUEST_SPAN) instanceof Span span) {
            spanConsumer.accept(span);
        }
    }

    @Override
    public void filter(HttpRequest request, HttpResponse response, HttpHandler next)
            throws IOException
    {
        if (tracingDisabled) {
            next.handle(request, response);
            return;
        }

        Context parent = propagator.extract(Context.root(), request, RequestTextMapGetter.INSTANCE);
        String method = request.getMethod().toUpperCase(ENGLISH);
        Baggage baggage = Baggage.fromContext(parent);

        SpanBuilder spanBuilder = tracer.spanBuilder(method + " " + request.getRequestUri())
                .setParent(parent)
                .setSpanKind(SpanKind.SERVER)
                .setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, method)
                .setAttribute(UrlAttributes.URL_SCHEME, request.getScheme())
                .setAttribute(ServerAttributes.SERVER_ADDRESS, request.getServerName())
                .setAttribute(ServerAttributes.SERVER_PORT, getPort(request))
                .setAttribute(ClientAttributes.CLIENT_ADDRESS, request.getRemoteAddr())
                .setAttribute(NetworkAttributes.NETWORK_PROTOCOL_NAME, "http");
        baggage.forEach((key, entry) -> spanBuilder.setAttribute(BAGGAGE_ATTRIBUTE_PREFIX + key, entry.getValue()));

        String sessionId = request.getTlsSessionId();
        if (sessionId != null) {
            spanBuilder.setAttribute(TlsIncubatingAttributes.TLS_ESTABLISHED, true);
            spanBuilder.setAttribute(TlsIncubatingAttributes.TLS_CIPHER, request.getTlsCipherSuite());
        }

        if (request.getProtocol().equalsIgnoreCase("HTTP/1.1")) {
            spanBuilder.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_VERSION, "1.1");
        }
        else if (request.getProtocol().equalsIgnoreCase("HTTP/2.0")) {
            spanBuilder.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_VERSION, "2.0");
        }

        if (request.getContentLengthLong() > 0) {
            spanBuilder.setAttribute(HttpIncubatingAttributes.HTTP_REQUEST_BODY_SIZE, request.getContentLengthLong());
        }

        String target = getTarget(request);
        if (!isNullOrEmpty(target)) {
            spanBuilder.setAttribute(UrlAttributes.URL_PATH, target);
        }

        String userAgent = request.getHeader(USER_AGENT);
        if (!isNullOrEmpty(userAgent)) {
            spanBuilder.setAttribute(UserAgentAttributes.USER_AGENT_ORIGINAL, userAgent);
        }

        Span span = spanBuilder.startSpan();
        request.setAttribute(REQUEST_SPAN, span);

        try (Scope ignored = Context.current()
                .with(baggage)
                .with(span)
                .makeCurrent()) {
            next.handle(request, response);
            if (span.isRecording()) {
                int status = response.getStatus();
                span.setAttribute(HttpAttributes.HTTP_RESPONSE_STATUS_CODE, status);
                if (status >= 500) {
                    span.setStatus(StatusCode.ERROR);
                }
                String contentLength = response.getHeader(CONTENT_LENGTH);
                if (!isNullOrEmpty(contentLength)) {
                    try {
                        span.setAttribute(HttpIncubatingAttributes.HTTP_RESPONSE_BODY_SIZE, Long.parseLong(contentLength));
                    }
                    catch (NumberFormatException ignoredEx) {
                    }
                }
            }
        }
        catch (Throwable t) {
            span.setStatus(StatusCode.ERROR, t.getMessage());
            span.recordException(t, Attributes.of(EXCEPTION_ESCAPED, true));
            throw t;
        }
        finally {
            span.end();
        }
    }

    private static long getPort(HttpRequest request)
    {
        int port = request.getServerPort();
        if (port > 0) {
            return port;
        }
        return request.getScheme().equalsIgnoreCase("https") ? 443 : 80;
    }

    private static String getTarget(HttpRequest request)
    {
        String target = nullToEmpty(request.getRequestUri());
        String query = request.getQueryString();
        if (!isNullOrEmpty(query)) {
            target += "?" + query;
        }
        return target;
    }

    private static class RequestTextMapGetter
            implements TextMapGetter<HttpRequest>
    {
        public static final RequestTextMapGetter INSTANCE = new RequestTextMapGetter();

        @Override
        @SuppressWarnings("deprecation")
        public Iterable<String> keys(HttpRequest request)
        {
            return request.getHeaderNames();
        }

        @Override
        public String get(HttpRequest request, String key)
        {
            return request == null ? null : request.getHeader(key);
        }
    }
}
