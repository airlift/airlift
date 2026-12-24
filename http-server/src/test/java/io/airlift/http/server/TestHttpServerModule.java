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
package io.airlift.http.server;

import com.google.common.collect.ImmutableMap;
import com.google.common.net.MediaType;
import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Scopes;
import io.airlift.bootstrap.ApplicationConfigurationException;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.HttpUriBuilder;
import io.airlift.http.client.StaticBodyGenerator;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeInfo;
import io.airlift.node.testing.TestingNodeModule;
import io.airlift.tracing.TracingModule;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.weakref.jmx.guice.MBeanModule;

import javax.management.MBeanAttributeInfo;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static com.google.common.io.MoreFiles.deleteRecursively;
import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static com.google.common.net.MediaType.PLAIN_TEXT_UTF_8;
import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.HeaderNames.LOCATION;
import static io.airlift.http.client.HttpUriBuilder.uriBuilderFrom;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.http.server.HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE;
import static io.airlift.http.server.HttpServerBinder.httpServerBinder;
import static io.airlift.http.server.ServerFeature.LEGACY_URI_COMPLIANCE;
import static io.airlift.http.server.ServerFeature.REQUEST_CANCELLATION;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.nio.file.Files.createTempDirectory;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

@TestInstance(PER_CLASS)
@Execution(SAME_THREAD)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestHttpServerModule
{
    @Parameter
    private String serverImplementation;

    private File tempDir;

    @BeforeAll
    public void setupSuite()
    {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
    }

    @BeforeEach
    public void setup()
            throws IOException
    {
        tempDir = createTempDirectory(null).toFile();
    }

    @AfterEach
    public void tearDown()
            throws IOException
    {
        deleteRecursively(tempDir.toPath(), ALLOW_INSECURE);
    }

    @Test
    public void testCanConstructSingleServer()
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.port", "0")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> binder.bind(HttpHandler.class).to(DummyHandler.class));

        Injector injector = app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        HttpServer server = injector.getInstance(HttpServer.class);
        assertThat(server).isNotNull();
        assertThat(server.getImplementationName()).isEqualTo(serverImplementation);
    }

    @Test
    public void testCanConstructMultipleServers()
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.port", "0")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .put("internal.http-server.implementation", serverImplementation)
                .put("internal.http-server.http.port", "0")
                .put("internal.http-server.log.path", new File(tempDir, "internal-http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule("internal-server", Internal.class, "internal"),
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> {
                    binder.bind(Key.get(HttpHandler.class, Internal.class)).to(DummyHandler.class);
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    // Bind real MBeanServer so we can test exposing multiple servers via JMX
                    binder.bind(MBeanServer.class).toInstance(ManagementFactory.getPlatformMBeanServer());
                });

        Injector injector = app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        HttpServer primaryServer = injector.getInstance(HttpServer.class);
        HttpServerInfo primaryInfo = injector.getInstance(HttpServerInfo.class);

        HttpServer secondaryServer = injector.getInstance(Key.get(HttpServer.class, Internal.class));
        HttpServerInfo secondaryInfo = injector.getInstance(Key.get(HttpServerInfo.class, Internal.class));

        assertThat(primaryServer).isNotNull();
        assertThat(secondaryServer).isNotNull();

        assertThat(primaryServer).isNotEqualTo(secondaryServer);
        assertThat(primaryInfo.getHttpUri()).isNotEqualTo(secondaryInfo.getHttpUri());
    }

    @Test
    public void testStopUnregistersJettyMBeans()
    {
        MBeanServer mBeanServer = MBeanServerFactory.createMBeanServer();
        try {
            Set<ObjectName> initialMBeans = mBeanServer.queryNames(null, null);
            Bootstrap app = new Bootstrap(
                    new MBeanModule(),
                    new HttpServerModule(),
                    new TestingNodeModule(),
                    new TracingModule("airlift.http-server", "1.0"),
                    binder -> {
                        binder.bind(HttpHandler.class).to(DummyHandler.class);
                        binder.bind(MBeanServer.class).toInstance(mBeanServer);
                    });

            Injector injector = app
                    .setRequiredConfigurationProperties(Map.of(
                            "http-server.implementation", serverImplementation,
                            "http-server.http.port", "0",
                            "http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath()))
                    .doNotInitializeLogging()
                    .quiet()
                    .initialize();

            LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
            try {
                assertThat(mBeanServer.queryNames(null, null)).hasSizeGreaterThan(initialMBeans.size());
            }
            finally {
                lifeCycleManager.stop();
            }

            assertThat(mBeanServer.queryNames(null, null)).containsExactlyInAnyOrderElementsOf(initialMBeans);
        }
        finally {
            MBeanServerFactory.releaseMBeanServer(mBeanServer);
        }
    }

    @Test
    public void testStopCompletesCleanupAndPreservesFailureOrder()
            throws Exception
    {
        AutoCloseable step1 = mock(AutoCloseable.class);
        AutoCloseable step2 = mock(AutoCloseable.class);
        AutoCloseable step3 = mock(AutoCloseable.class);
        RuntimeException stopFailure = new RuntimeException("stop failure");
        RuntimeException destroyFailure = new RuntimeException("destroy failure");
        RuntimeException shutdownFailure = new RuntimeException("shutdown failure");
        doThrow(stopFailure).when(step1).close();
        doThrow(destroyFailure).when(step2).close();
        doThrow(shutdownFailure).when(step3).close();

        assertThatThrownBy(() -> HttpServer.stopServer(step1, step2, step3))
                .isSameAs(stopFailure)
                .hasSuppressedException(destroyFailure)
                .hasSuppressedException(shutdownFailure);

        InOrder cleanupOrder = inOrder(step1, step2, step3);
        cleanupOrder.verify(step1).close();
        cleanupOrder.verify(step2).close();
        cleanupOrder.verify(step3).close();

        AutoCloseable selfSuppressing1 = mock(AutoCloseable.class);
        AutoCloseable selfSuppressing2 = mock(AutoCloseable.class);
        RuntimeException repeatedFailure = new RuntimeException("repeated failure");
        doThrow(repeatedFailure).when(selfSuppressing1).close();
        doThrow(repeatedFailure).when(selfSuppressing2).close();

        assertThatThrownBy(() -> HttpServer.stopServer(selfSuppressing1, selfSuppressing2, null))
                .isSameAs(repeatedFailure)
                .hasNoSuppressedExceptions();
    }

    @Test
    public void testRequestCancellationFilterIsDisabledByDefault()
            throws Exception
    {
        assertRequestCancellationAttribute(false);
    }

    @Test
    public void testRequestCancellationFilterIsEnabledByFeature()
            throws Exception
    {
        assertRequestCancellationAttribute(true);
    }

    @Test
    public void testBackendJmxAttributes()
            throws Exception
    {
        MBeanServer mBeanServer = MBeanServerFactory.createMBeanServer();
        try {
            Bootstrap app = new Bootstrap(
                    new MBeanModule(),
                    new HttpServerModule(),
                    new TestingNodeModule(),
                    new TracingModule("airlift.http-server", "1.0"),
                    binder -> {
                        binder.bind(HttpHandler.class).to(DummyHandler.class);
                        binder.bind(MBeanServer.class).toInstance(mBeanServer);
                    });

            Injector injector = app
                    .setRequiredConfigurationProperties(Map.of(
                            "http-server.implementation", serverImplementation,
                            "http-server.http.port", "0",
                            "http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath()))
                    .doNotInitializeLogging()
                    .quiet()
                    .initialize();

            LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
            try {
                ObjectName httpServerName = mBeanServer.queryNames(new ObjectName("io.airlift.http.server:*"), null).stream()
                        .filter(name -> "HttpServer".equals(name.getKeyProperty("name")))
                        .findFirst()
                        .orElseThrow();
                Set<String> attributes = Arrays.stream(mBeanServer.getMBeanInfo(httpServerName).getAttributes())
                        .map(MBeanAttributeInfo::getName)
                        .collect(Collectors.toSet());

                if ("jetty".equals(serverImplementation)) {
                    assertThat(attributes).contains("LeakedBuffers");
                    assertThat(attributes).anyMatch(attr -> attr.startsWith("ServerThreadPool."));
                }
                else {
                    assertThat(attributes).anyMatch(attr -> attr.startsWith("AllocatorStats."));
                    assertThat(mBeanServer.queryNames(new ObjectName("*:type=NettyHttpServer,*"), null)).isEmpty();
                    assertThat(mBeanServer.queryNames(new ObjectName("*:name=NettyHttpServer,*"), null)).isEmpty();
                }
            }
            finally {
                lifeCycleManager.stop();
            }
        }
        finally {
            MBeanServerFactory.releaseMBeanServer(mBeanServer);
        }
    }

    @Test
    public void testServletFilterMultibinding()
            throws Exception
    {
        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> {
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    newSetBinder(binder, Filter.class).addBinding().to(TeapotServletFilter.class).in(Scopes.SINGLETON);
                })
                .setRequiredConfigurationProperties(Map.of(
                        "http-server.implementation", serverImplementation,
                        "http-server.http.port", "0",
                        "http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath()))
                .doNotInitializeLogging()
                .quiet();

        if ("netty".equals(serverImplementation)) {
            assertThatThrownBy(app::initialize)
                    .rootCause()
                    .hasMessageContaining("jakarta.servlet.Filter multibindings are not supported");
            return;
        }

        Injector injector = app.initialize();
        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        try (HttpClient client = new NettyHttpClient()) {
            URI httpUri = injector.getInstance(HttpServerInfo.class).getHttpUri();
            StatusResponse response = client.execute(prepareGet().setUri(httpUri).build(), createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(418);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    @Test
    public void testMaxRequestBodySizeEnforced()
            throws Exception
    {
        Injector injector = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> binder.bind(HttpHandler.class).toInstance((request, response) -> {
                    request.getInputStream().readAllBytes();
                    response.setStatus(200);
                }))
                .setRequiredConfigurationProperties(Map.of(
                        "http-server.implementation", serverImplementation,
                        "http-server.http.port", "0",
                        "http-server.max-request-body-size", "16B",
                        "http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath()))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        try (HttpClient client = new NettyHttpClient()) {
            URI httpUri = injector.getInstance(HttpServerInfo.class).getHttpUri();
            byte[] oversized = "x".repeat(128).getBytes(StandardCharsets.UTF_8);
            StatusResponse response = client.execute(
                    preparePost().setUri(httpUri).setBodyGenerator(StaticBodyGenerator.createStaticBodyGenerator(oversized)).build(),
                    createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(413);
        }
        finally {
            lifeCycleManager.stop();
        }
    }

    @Test
    public void testUnsupportedNettyConfigPropertiesFailStartup()
    {
        assumeTrue("netty".equals(serverImplementation));

        for (String property : List.of("http-server.notify-remote-async-errors", "http-server.track-memory-allocations")) {
            Bootstrap app = new Bootstrap(
                    new HttpServerModule(),
                    new TestingNodeModule(),
                    new TracingModule("airlift.http-server", "1.0"),
                    binder -> binder.bind(HttpHandler.class).to(DummyHandler.class))
                    .setRequiredConfigurationProperties(Map.of(
                            "http-server.implementation", "netty",
                            "http-server.http.port", "0",
                            "http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath(),
                            property, "true"))
                    .doNotInitializeLogging()
                    .quiet();

            assertThatThrownBy(app::initialize)
                    .hasMessageContaining(property);
        }
    }

    @Test
    public void testHttpServerUri()
            throws Exception
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.port", "0")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> binder.bind(HttpHandler.class).to(DummyHandler.class));

        Injector injector = app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        NodeInfo nodeInfo = injector.getInstance(NodeInfo.class);
        HttpServer server = injector.getInstance(HttpServer.class);
        assertThat(server).isNotNull();
        server.start();
        try {
            HttpServerInfo httpServerInfo = injector.getInstance(HttpServerInfo.class);
            assertThat(httpServerInfo).isNotNull();
            assertThat(httpServerInfo.getHttpUri()).isNotNull();
            assertThat(httpServerInfo.getHttpUri().getScheme()).isEqualTo("http");
            assertThat(httpServerInfo.getHttpUri().getHost()).isEqualTo(nodeInfo.getInternalAddress());
            assertThat(httpServerInfo.getHttpsUri()).isNull();
        }
        catch (Exception e) {
            server.stop();
        }
    }

    private void assertRequestCancellationAttribute(boolean enabled)
            throws Exception
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.port", "0")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> {
                    binder.bind(HttpHandler.class).to(RequestCancellationAttributeHandler.class);
                    if (enabled) {
                        httpServerBinder(binder).withFeature(REQUEST_CANCELLATION);
                    }
                });

        Injector injector = app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .initialize();

        HttpServer server = injector.getInstance(HttpServer.class);
        server.start();
        try (HttpClient client = new NettyHttpClient()) {
            URI httpUri = injector.getInstance(HttpServerInfo.class).getHttpUri();
            StringResponse response = client.execute(prepareGet().setUri(httpUri).build(), createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK.code());
            assertThat(response.getBody()).isEqualTo(Boolean.toString(enabled));
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testHttpConfigIsUnusedWhenHttpDisabled()
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.enabled", "false")
                .put("http-server.http.port", "0")
                .put("http-server.http.accept-queue-size", "1")
                .put("http-server.https.enabled", "true")
                .put("http-server.https.automatic-shared-secret", "secret")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> binder.bind(HttpHandler.class).to(DummyHandler.class));

        assertThatThrownBy(() -> app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize())
                .isInstanceOfSatisfying(ApplicationConfigurationException.class, e -> assertThat(e.getErrors())
                        .anySatisfy(error -> assertThat(error.getMessage()).contains("Configuration property 'http-server.http.port' was not used"))
                        .anySatisfy(error -> assertThat(error.getMessage()).contains("Configuration property 'http-server.http.accept-queue-size' was not used")));
    }

    @Test
    public void testServer()
            throws Exception
    {
        doTestServerCompliance(true);
        doTestServerCompliance(false);
    }

    public void doTestServerCompliance(boolean enableLegacyUriCompliance)
            throws Exception
    {
        Map<String, String> properties = new ImmutableMap.Builder<String, String>()
                .put("http-server.implementation", serverImplementation)
                .put("http-server.http.port", "0")
                .put("http-server.log.path", new File(tempDir, "http-request.log").getAbsolutePath())
                .build();

        Bootstrap app = new Bootstrap(
                new HttpServerModule(),
                new TestingNodeModule(),
                new TracingModule("airlift.http-server", "1.0"),
                binder -> {
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    newSetBinder(binder, HttpFilter.class).addBinding().to(DummyFilter.class).in(Scopes.SINGLETON);
                    httpServerBinder(binder).bindResource("/", "webapp/user").withWelcomeFile("user-welcome.txt");
                    httpServerBinder(binder).bindResource("/", "webapp/user2");
                    httpServerBinder(binder).bindResource("path", "webapp/user").withWelcomeFile("user-welcome.txt");
                    httpServerBinder(binder).bindResource("path", "webapp/user2");
                    if (enableLegacyUriCompliance) {
                        httpServerBinder(binder).withFeature(LEGACY_URI_COMPLIANCE);
                    }
                });

        Injector injector = app
                .setRequiredConfigurationProperties(properties)
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        HttpServerInfo httpServerInfo = injector.getInstance(HttpServerInfo.class);

        HttpServer server = injector.getInstance(HttpServer.class);
        server.start();

        try (HttpClient client = new NettyHttpClient()) {
            // test servlet bound correctly
            URI httpUri = httpServerInfo.getHttpUri();
            StatusResponse response = client.execute(prepareGet().setUri(httpUri).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);

            // test filter bound correctly
            response = client.execute(prepareGet().setUri(httpUri.resolve("/filter")).build(), createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(402);

            if (enableLegacyUriCompliance) {
                // test legacy URI code for encoded slashes
                response = client.execute(prepareGet().setUri(httpUri.resolve("/slashtest/one/two%2fthree/four/%2f/five")).build(), createStatusResponseHandler());
                assertThat(response.getStatusCode()).isEqualTo(200);

                // encoded slashes must not escape the resource base, so these reach the handler, which returns an empty body
                for (String path : List.of("/..%2fadmin/admin.txt", "/path/..%2fadmin%2fadmin.txt", "/x%2f..%2f..%2fadmin%2fadmin.txt")) {
                    StringResponse escaped = client.execute(prepareGet().setUri(httpUri.resolve(path)).build(), createStringResponseHandler());
                    assertThat(escaped.getStatusCode()).as(path).isEqualTo(200);
                    assertThat(escaped.getBody()).as(path).isEmpty();
                }
            }

            // test http resources
            assertResource(httpUri, client, "", "welcome user!");
            assertResource(httpUri, client, "user-welcome.txt", "welcome user!");
            assertResource(httpUri, client, "user.txt", "user");
            assertResource(httpUri, client, "user2.txt", "user2");
            assertRedirect(httpUri, client, "path", "/path/");
            assertResource(httpUri, client, "path/", "welcome user!");
            assertResource(httpUri, client, "path/user-welcome.txt", "welcome user!");
            assertResource(httpUri, client, "path/user.txt", "user");
            assertResource(httpUri, client, "path/user2.txt", "user2");
        }
        finally {
            server.stop();
        }
    }

    private void assertResource(URI baseUri, HttpClient client, String path, String contents)
    {
        HttpUriBuilder uriBuilder = uriBuilderFrom(baseUri);
        StringResponse response = client.execute(prepareGet().setUri(uriBuilder.appendPath(path).build()).build(), createStringResponseHandler());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK.code());
        assertThat(response.getHeader(CONTENT_TYPE))
                .as(CONTENT_TYPE + " header is present")
                .hasValueSatisfying(value -> assertThat(PLAIN_TEXT_UTF_8.is(MediaType.parse(value))).isTrue());
        assertThat(response.getBody().trim()).isEqualTo(contents);
    }

    private void assertRedirect(URI baseUri, HttpClient client, String path, String redirect)
    {
        HttpUriBuilder uriBuilder = uriBuilderFrom(baseUri);
        StringResponse response = client.execute(
                prepareGet()
                        .setFollowRedirects(false)
                        .setUri(uriBuilder.appendPath(path).build())
                        .build(),
                createStringResponseHandler());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TEMPORARY_REDIRECT.code());
        assertThat(response.getHeader(LOCATION)).hasValue(redirect);
        assertThat(response.getHeader(CONTENT_TYPE)).as(CONTENT_TYPE + " header should be absent").isEmpty();
        assertThat(response.getBody()).as("Response body").isEqualTo("");
    }

    @Retention(RUNTIME)
    @Target({FIELD, PARAMETER, METHOD})
    @BindingAnnotation
    public @interface Internal {}

    public static class RequestCancellationAttributeHandler
            implements HttpHandler
    {
        @Override
        public void handle(HttpRequest request, HttpResponse response)
                throws IOException
        {
            Object cancellation = request.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE);
            response.setStatus(200);
            response.getWriter().write(Boolean.toString(cancellation instanceof CompletableFuture<?>));
        }
    }

    public static class TeapotServletFilter
            implements Filter
    {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException
        {
            ((HttpServletResponse) response).setStatus(418);
        }
    }
}
