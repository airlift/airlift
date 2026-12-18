package io.airlift.http.server;

import jakarta.servlet.ServletRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.http.server.RequestCancellationServletFilter.REQUEST_CANCELLATION_ATTRIBUTE;
import static org.assertj.core.api.Assertions.assertThat;

public class TestRequestCancellationServletFilter
{
    @Test
    public void testRequestCancellationIsStoredBeforeFilterChainRuns()
            throws Exception
    {
        ServletRequest request = testingServletRequest();
        AtomicReference<Object> chainCancellation = new AtomicReference<>();

        new RequestCancellationServletFilter().doFilter(
                request,
                null,
                (servletRequest, _) -> chainCancellation.set(servletRequest.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE)));

        assertThat(chainCancellation.get()).isInstanceOf(CompletableFuture.class);
    }

    @Test
    public void testExistingNettyRequestCancellationAttributeIsPreserved()
            throws Exception
    {
        ServletRequest request = testingServletRequest();
        CompletableFuture<Void> nettyCancellation = new CompletableFuture<>();
        request.setAttribute(REQUEST_CANCELLATION_ATTRIBUTE, nettyCancellation);
        AtomicReference<Object> chainCancellation = new AtomicReference<>();

        new RequestCancellationServletFilter().doFilter(
                request,
                null,
                (servletRequest, _) -> chainCancellation.set(servletRequest.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE)));

        assertThat(chainCancellation.get()).isSameAs(nettyCancellation);
        assertThat(nettyCancellation).isNotDone();
    }

    @Test
    public void testAsyncTimeoutCancelsRequest()
    {
        CompletableFuture<Void> cancellation = new CompletableFuture<>();

        new RequestCancellationServletFilter.CancellationAsyncListener(
                cancellation,
                new RequestCancellationServletFilter.CancellationCleanup(cancellation))
                .onTimeout(null);

        assertThat(cancellation).isCancelled();
    }

    @Test
    public void testAsyncErrorCancelsRequest()
    {
        CompletableFuture<Void> cancellation = new CompletableFuture<>();

        new RequestCancellationServletFilter.CancellationAsyncListener(
                cancellation,
                new RequestCancellationServletFilter.CancellationCleanup(cancellation))
                .onError(null);

        assertThat(cancellation).isCancelled();
    }

    private static ServletRequest testingServletRequest()
    {
        Map<String, Object> attributes = new HashMap<>();
        return (ServletRequest) Proxy.newProxyInstance(
                TestRequestCancellationServletFilter.class.getClassLoader(),
                new Class<?>[] {ServletRequest.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> attributes.get((String) args[0]);
                    case "getAttributeNames" -> Collections.enumeration(attributes.keySet());
                    case "setAttribute" -> {
                        attributes.put((String) args[0], args[1]);
                        yield null;
                    }
                    case "removeAttribute" -> {
                        attributes.remove((String) args[0]);
                        yield null;
                    }
                    case "isAsyncStarted" -> false;
                    case "getAsyncContext" -> throw new IllegalStateException("async is not started");
                    case "toString" -> "testing servlet request";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> returnType)
    {
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == double.class) {
            return 0.0;
        }
        if (returnType == float.class) {
            return 0.0f;
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == char.class) {
            return (char) 0;
        }
        throw new IllegalArgumentException("Unexpected primitive return type: " + returnType);
    }
}
