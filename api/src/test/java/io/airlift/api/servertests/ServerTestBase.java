package io.airlift.api.servertests;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.Closer;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.TypeLiteral;
import io.airlift.api.binding.ApiModule;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.jaxrs.JaxrsModule;
import io.airlift.json.JsonModule;
import io.airlift.node.NodeModule;
import jakarta.ws.rs.core.UriBuilder;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class ServerTestBase
{
    @Parameter
    protected String serverImplementation;

    protected Closer closer;
    protected URI baseUri;
    protected NettyHttpClient httpClient;
    protected final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();
    protected JsonMapper jsonMapper;
    protected Injector injector;

    private final Optional<Class<?>> maybeServiceClass;
    private final Consumer<ApiModule.Builder> builderConsumer;
    private final Iterable<Module> additionalModules;

    public ServerTestBase()
    {
        this(Optional.empty(), _ -> {});
    }

    protected ServerTestBase(Consumer<ApiModule.Builder> builderConsumer)
    {
        this(Optional.empty(), builderConsumer);
    }

    protected ServerTestBase(Class<?> serviceClass)
    {
        this(serviceClass, _ -> {});
    }

    protected ServerTestBase(Class<?> serviceClass, Consumer<ApiModule.Builder> builderConsumer)
    {
        this(Optional.of(serviceClass), builderConsumer);
    }

    protected ServerTestBase(Class<?> serviceClass, Consumer<ApiModule.Builder> builderConsumer, Module... additionalModules)
    {
        this(Optional.of(serviceClass), builderConsumer, ImmutableList.copyOf(additionalModules));
    }

    private ServerTestBase(Optional<Class<?>> maybeServiceClass, Consumer<ApiModule.Builder> builderConsumer)
    {
        this(maybeServiceClass, builderConsumer, ImmutableList.of());
    }

    private ServerTestBase(Optional<Class<?>> maybeServiceClass, Consumer<ApiModule.Builder> builderConsumer, Iterable<Module> additionalModules)
    {
        this.maybeServiceClass = maybeServiceClass;
        this.builderConsumer = builderConsumer;
        this.additionalModules = additionalModules;
    }

    @BeforeParameterizedClassInvocation(injectArguments = false)
    public void startServer()
    {
        startServer(serverImplementation);
    }

    protected void startServer(String implementation)
    {
        counters.clear();
        closer = Closer.create();
        httpClient = new NettyHttpClient("testing", new HttpClientConfig());

        ImmutableList.Builder<Module> modules = ImmutableList.<Module>builder()
                .add(new NodeModule())
                .add(new TestingHttpServerModule(getClass().getName()))
                .add(binder -> binder.bind(new TypeLiteral<Map<String, AtomicInteger>>() {}).toInstance(counters))
                .add(new JsonModule())
                .add(new JaxrsModule());

        ApiModule.Builder builder = ApiModule.builder()
                .addApi(apiBuilder -> maybeServiceClass.ifPresent(apiBuilder::add));
        builderConsumer.accept(builder);
        Module apiModule = builder.build();
        modules.add(apiModule);
        modules.addAll(additionalModules);

        ImmutableMap.Builder<String, String> serverProperties = ImmutableMap.<String, String>builder()
                .put("node.environment", "testing")
                .put("http-server.implementation", implementation);

        Bootstrap app = new Bootstrap(modules.build());
        injector = app
                .setRequiredConfigurationProperties(serverProperties.build())
                .quiet()
                .doNotInitializeLogging()
                .initialize();
        LifeCycleManager lifeCycleManager = injector.getInstance(LifeCycleManager.class);
        closer.register(lifeCycleManager::stop);
        closer.register(httpClient);
        HttpServerInfo httpServerInfo = injector.getInstance(HttpServerInfo.class);
        baseUri = UriBuilder.fromUri(httpServerInfo.getHttpsUri() != null ? httpServerInfo.getHttpsUri() : httpServerInfo.getHttpUri())
                .host("localhost")
                .build();

        jsonMapper = injector.getInstance(JsonMapper.class);
    }

    @AfterParameterizedClassInvocation(injectArguments = false)
    public void tearDown()
            throws IOException
    {
        if (closer != null) {
            closer.close();
        }
    }
}
