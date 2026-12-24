/*
 * Copyright 2010 Proofpoint, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.server.testing;

import com.google.common.collect.ImmutableSet;
import com.google.common.net.HttpHeaders;
import com.google.common.net.MediaType;
import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.HttpUriBuilder;
import io.airlift.http.client.Request;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StringResponseHandler;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.ServerFeature;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeInfo;
import io.airlift.node.testing.TestingNodeModule;
import io.airlift.units.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.annotation.Retention;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.google.common.net.MediaType.PLAIN_TEXT_UTF_8;
import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_FOR;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_HOST;
import static io.airlift.http.client.HttpUriBuilder.uriBuilderFrom;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.http.server.HttpServerBinder.httpServerBinder;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public abstract class AbstractTestTestingHttpServer
{
    @Parameter
    private String serverImplementation;

    private final Set<ServerFeature> serverFeatures;

    AbstractTestTestingHttpServer(boolean enableVirtualThreads, boolean enableLegacyUriCompliance, boolean enableCaseSensitiveHeaderCache)
    {
        this.serverFeatures = ServerFeature.builder()
                .withVirtualThreads(enableVirtualThreads)
                .withLegacyUriCompliance(enableLegacyUriCompliance)
                .withCaseSensitiveHeaderCache(enableCaseSensitiveHeaderCache)
                .build();
    }

    @BeforeAll
    public void setupSuite()
    {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
    }

    @Test
    public void testInitialization()
            throws Exception
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();
        TestingHttpServer server = createTestingHttpServer(serverFeatures, handler);

        try {
            server.start();
            assertThat(server.getPort()).isGreaterThan(0);
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testRequest()
            throws Exception
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();
        TestingHttpServer server = createTestingHttpServer(serverFeatures, handler);

        try {
            server.start();

            try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
                StatusResponse response = client.execute(prepareGet().setUri(server.getBaseUrl()).build(), createStatusResponseHandler());

                assertThat(response.getStatusCode()).isEqualTo(200);
                assertThat(handler.getCallCount()).isEqualTo(1);
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testFilteredRequest()
            throws Exception
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();
        DummyFilter filter = new DummyFilter();
        TestingHttpServer server = createTestingHttpServerWithFilter(serverFeatures, handler, filter);

        try {
            server.start();

            try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
                StatusResponse response = client.execute(prepareGet().setUri(server.getBaseUrl()).build(), createStatusResponseHandler());

                assertThat(response.getStatusCode()).isEqualTo(200);
                assertThat(handler.getCallCount()).isEqualTo(1);
                assertThat(filter.getCallCount()).isEqualTo(1);
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testGuiceInjectionWithoutFilters()
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();

        Bootstrap app = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName()),
                binder -> {
                    binder.bind(HttpHandler.class).toInstance(handler);
                });

        Injector injector = app
                .setRequiredConfigurationProperties(Map.of("http-server.implementation", serverImplementation))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        TestingHttpServer server = injector.getInstance(TestingHttpServer.class);

        try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
            StatusResponse response = client.execute(prepareGet().setUri(server.getBaseUrl()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(handler.getCallCount()).isEqualTo(1);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    @Test
    public void testGuiceInjectionWithFilters()
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();
        DummyFilter filter = new DummyFilter();

        Bootstrap app = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName()),
                binder -> {
                    binder.bind(HttpHandler.class).toInstance(handler);
                    newSetBinder(binder, HttpFilter.class).addBinding().toInstance(filter);
                });

        Injector injector = app
                .setRequiredConfigurationProperties(Map.of("http-server.implementation", serverImplementation))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        TestingHttpServer server = injector.getInstance(TestingHttpServer.class);

        try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
            StatusResponse response = client.execute(prepareGet().setUri(server.getBaseUrl()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(handler.getCallCount()).isEqualTo(1);
            assertThat(filter.getCallCount()).isEqualTo(1);
        }

        finally {
            lifeCycleManager.stop();
        }
    }

    @Test
    public void testGuiceInjectionWithResources()
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();

        Bootstrap app = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName()),
                binder -> {
                    binder.bind(HttpHandler.class).toInstance(handler);
                    httpServerBinder(binder).bindResource("/", "webapp/user").withWelcomeFile("user-welcome.txt");
                    httpServerBinder(binder).bindResource("/", "webapp/user2");
                    httpServerBinder(binder).bindResource("path", "webapp/user").withWelcomeFile("user-welcome.txt");
                    httpServerBinder(binder).bindResource("path", "webapp/user2");
                    httpServerBinder(binder).withFeatures(serverFeatures);
                });

        Injector injector = app
                .setRequiredConfigurationProperties(Map.of("http-server.implementation", serverImplementation))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        TestingHttpServer server = injector.getInstance(TestingHttpServer.class);

        try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
            // test http resources
            URI uri = server.getBaseUrl();
            assertResource(uri, client, "", "welcome user!");
            assertResource(uri, client, "user-welcome.txt", "welcome user!");
            assertResource(uri, client, "user.txt", "user");
            assertResource(uri, client, "user2.txt", "user2");
            assertResource(uri, client, "path", "welcome user!");
            assertResource(uri, client, "path/", "welcome user!");
            assertResource(uri, client, "path/user-welcome.txt", "welcome user!");
            assertResource(uri, client, "path/user.txt", "user");
            assertResource(uri, client, "path/user2.txt", "user2");

            // verify that handler did not receive resource requests
            assertThat(handler.getCallCount()).isEqualTo(0);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    @Test
    public void testQualifiedGuiceInjectionWithFilters()
    {
        skipUnlessJdkHasVirtualThreads();
        DummyHandler handler = new DummyHandler();
        DummyFilter filter = new DummyFilter();

        Bootstrap app = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName(), 0, TestServer.class, "test-server"),
                binder -> {
                    binder.bind(Key.get(HttpHandler.class, TestServer.class)).toInstance(handler);
                    newSetBinder(binder, Key.get(HttpFilter.class, TestServer.class)).addBinding().toInstance(filter);
                    httpServerBinder(binder, TestServer.class).withFeatures(serverFeatures);
                });

        Injector injector = app
                .setRequiredConfigurationProperties(Map.of("test-server.http-server.implementation", serverImplementation))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        assertThat(injector.getExistingBinding(Key.get(new TypeLiteral<Set<HttpFilter>>() {}))).isNull();
        assertThat(injector.getExistingBinding(Key.get(new TypeLiteral<Set<HttpFilter>>() {}, TestServer.class))).isNotNull();

        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        TestingHttpServer server = injector.getInstance(Key.get(TestingHttpServer.class, TestServer.class));

        try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
            StatusResponse response = client.execute(prepareGet().setUri(server.getBaseUrl()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(handler.getCallCount()).isEqualTo(1);
            assertThat(filter.getCallCount()).isEqualTo(1);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    @SuppressWarnings("SynchronizationOnLocalVariableOrMethodParameter")
    @Test
    public void testHeaderCaseSensitivity()
            throws Exception
    {
        DummyHandler handler = new DummyHandler();
        TestingHttpServer server = createTestingHttpServer(serverFeatures, handler);

        try {
            server.start();

            String contentType = "text/plain; charset=UTF-8";
            String finalContentType = "text/plain; charset=utf-8";

            try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
                // run a few times to prime the Jetty cache
                for (int i = 0; i < 3; ++i) {
                    Request request = prepareGet()
                            .setUri(server.getBaseUrl())
                            .setHeader(CONTENT_TYPE, (i > 1) ? finalContentType : contentType)
                            .build();
                    client.execute(request, createStatusResponseHandler());
                }
            }

            String contentTypeHeader;
            synchronized (handler) {
                contentTypeHeader = handler.contentTypeHeader;
            }
            assertThat(contentTypeHeader).isEqualTo(finalContentType);
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testForwardedHeaderIsRejected()
            throws Exception
    {
        DummyHandler handler = new DummyHandler();
        TestingHttpServer server = createTestingHttpServer(serverFeatures, handler);

        try {
            server.start();
            try (HttpClient client = new NettyHttpClient(new HttpClientConfig().setConnectTimeout(new Duration(1, SECONDS)))) {
                Request request = prepareGet()
                        .setUri(server.getBaseUrl())
                        .setHeader(X_FORWARDED_FOR, "129.0.0.1")
                        .setHeader(X_FORWARDED_HOST, "localhost.localdomain")
                        .build();
                StringResponseHandler.StringResponse execute = client.execute(request, createStringResponseHandler());
                assertThat(execute.getStatusCode()).isEqualTo(406);
                assertThat(execute.getBody())
                        .containsAnyOf("Server configuration does not allow processing of the X-Forwarded-For", "Server configuration does not allow processing of the X-Forwarded-Host");
            }
        }
        finally {
            server.stop();
        }
    }

    private void skipUnlessJdkHasVirtualThreads()
    {
        // Virtual threads are standard on JDK 25
    }

    private static void assertResource(URI baseUri, HttpClient client, String path, String contents)
    {
        HttpUriBuilder uriBuilder = uriBuilderFrom(baseUri);
        StringResponseHandler.StringResponse data = client.execute(prepareGet().setUri(uriBuilder.appendPath(path).build()).build(), createStringResponseHandler());
        assertThat(data.getStatusCode()).isEqualTo(HttpStatus.OK.code());
        assertThat(data.getHeader(CONTENT_TYPE))
                .as(CONTENT_TYPE + " header is present")
                .hasValueSatisfying(value -> assertThat(PLAIN_TEXT_UTF_8.is(MediaType.parse(value))).isTrue());
        assertThat(data.getBody().trim()).isEqualTo(contents);
    }

    private TestingHttpServer createTestingHttpServer(Set<ServerFeature> serverFeatures, DummyHandler handler)
            throws IOException
    {
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerConfig config = new HttpServerConfig().setImplementation(serverImplementation);
        HttpConfig httpConfig = new HttpConfig().setHttpPort(0);
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.of(httpConfig), Optional.empty(), nodeInfo);
        return new TestingHttpServer("testing", httpServerInfo, nodeInfo, config, handler, serverFeatures);
    }

    private TestingHttpServer createTestingHttpServerWithFilter(Set<ServerFeature> serverFeatures, DummyHandler handler, DummyFilter filter)
            throws IOException
    {
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerConfig config = new HttpServerConfig().setImplementation(serverImplementation);
        HttpConfig httpConfig = new HttpConfig().setHttpPort(0);
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.of(httpConfig), Optional.empty(), nodeInfo);
        return new TestingHttpServer("testing", httpServerInfo, nodeInfo, config, Optional.of(httpConfig), Optional.empty(), handler, ImmutableSet.of(filter), ImmutableSet.of(), serverFeatures, ClientCertificate.NONE);
    }

    static class DummyHandler
            implements HttpHandler
    {
        private int callCount;
        private String contentTypeHeader;

        public synchronized int getCallCount()
        {
            return callCount;
        }

        @Override
        public synchronized void handle(HttpRequest req, HttpResponse resp)
        {
            ++callCount;
            resp.setStatus(200);
            contentTypeHeader = req.getHeader(HttpHeaders.CONTENT_TYPE);
        }
    }

    static class DummyFilter
            implements HttpFilter
    {
        private final AtomicInteger callCount = new AtomicInteger();

        public int getCallCount()
        {
            return callCount.get();
        }

        @Override
        public void filter(HttpRequest request, HttpResponse response, HttpHandler next)
                throws IOException
        {
            callCount.incrementAndGet();
            next.handle(request, response);
        }
    }

    @Retention(RUNTIME)
    @BindingAnnotation
    private @interface TestServer {}
}
