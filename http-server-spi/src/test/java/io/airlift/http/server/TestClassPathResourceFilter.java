package io.airlift.http.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestClassPathResourceFilter
{
    @Test
    public void testGetContentTypesAndBody()
            throws Exception
    {
        verifyGet("/static/hello.html", "text/html; charset=utf-8", "<h1>hi</h1>");
        verifyGet("/static/app.js", "application/javascript", "console.log(1);");
        verifyGet("/static/style.css", "text/css; charset=utf-8", "body {}");
        verifyGet("/static/data.json", "application/json", "{\"ok\":true}");
    }

    private static void verifyGet(String path, String expectedContentType, String expectedBody)
            throws Exception
    {
        ClassPathResourceFilter filter = new ClassPathResourceFilter("/static", "classpath-test", List.of("hello.html"));
        RecordingResponse response = new RecordingResponse();
        AtomicBoolean nextCalled = new AtomicBoolean();

        filter.filter(fakeRequest("GET", path), response.proxy(), (_, _) -> nextCalled.set(true));

        assertThat(nextCalled.get()).isFalse();
        assertThat(response.status.get()).isEqualTo(200);
        assertThat(response.headers.get("Content-Type")).isEqualTo(expectedContentType);
        assertThat(response.body.toString(UTF_8).trim()).isEqualTo(expectedBody);
    }

    @Test
    public void testHeadReturnsHeadersWithoutBody()
            throws Exception
    {
        ClassPathResourceFilter filter = new ClassPathResourceFilter("/static", "classpath-test", List.of("hello.html"));
        RecordingResponse response = new RecordingResponse();

        filter.filter(fakeRequest("HEAD", "/static/hello.html"), response.proxy(), (_, _) -> {});

        assertThat(response.status.get()).isEqualTo(200);
        assertThat(response.headers.get("Content-Type")).isEqualTo("text/html; charset=utf-8");
        assertThat(response.body.size()).isZero();
    }

    @Test
    public void testUnsupportedMethodsReturn405()
            throws Exception
    {
        for (String method : List.of("POST", "DELETE", "PUT")) {
            ClassPathResourceFilter filter = new ClassPathResourceFilter("/static", "classpath-test", List.of("hello.html"));
            RecordingResponse response = new RecordingResponse();

            filter.filter(fakeRequest(method, "/static/hello.html"), response.proxy(), (_, _) -> {});

            assertThat(response.status.get()).as("method=%s", method).isEqualTo(405);
            assertThat(response.body.size()).isZero();
        }
    }

    private static HttpRequest fakeRequest(String method, String path)
    {
        return (HttpRequest) Proxy.newProxyInstance(
                TestClassPathResourceFilter.class.getClassLoader(),
                new Class<?>[] {HttpRequest.class},
                (_, m, _) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getPath" -> path;
                    case "getRequestUri" -> path;
                    case "getInputStream" -> InputStream.nullInputStream();
                    default -> null;
                });
    }

    private static final class RecordingResponse
    {
        private final AtomicInteger status = new AtomicInteger(200);
        private final Map<String, String> headers = new HashMap<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        HttpResponse proxy()
        {
            return (HttpResponse) Proxy.newProxyInstance(
                    TestClassPathResourceFilter.class.getClassLoader(),
                    new Class<?>[] {HttpResponse.class},
                    (_, m, args) -> switch (m.getName()) {
                        case "setStatus", "sendError" -> {
                            status.set((Integer) args[0]);
                            yield null;
                        }
                        case "getStatus" -> status.get();
                        case "setContentType" -> {
                            headers.put("Content-Type", (String) args[0]);
                            yield null;
                        }
                        case "setHeader" -> {
                            headers.put((String) args[0], (String) args[1]);
                            yield null;
                        }
                        case "getOutputStream" -> body;
                        case "getWriter" -> new PrintWriter((OutputStream) body, true, UTF_8);
                        default -> m.getReturnType() == boolean.class ? false : null;
                    });
        }
    }
}
