package io.airlift.mcp;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClient;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.jaxrs.JaxrsModule;
import io.airlift.json.JsonModule;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeModule;

import java.io.Closeable;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static io.airlift.http.client.HttpClientBinder.httpClientBinder;

public class TestingServer
        implements Closeable
{
    static {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
        logging.setLevel("io.modelcontextprotocol.spec.McpSchema", Level.ERROR);
    }

    private final Injector injector;

    public TestingServer(Map<String, String> properties, Optional<Module> additionalModule, Function<McpModule.Builder, Module> mcpModuleApplicator)
    {
        this("jetty", properties, additionalModule, mcpModuleApplicator);
    }

    public TestingServer(String httpServerImplementation, Map<String, String> properties, Optional<Module> additionalModule, Function<McpModule.Builder, Module> mcpModuleApplicator)
    {
        Module mcpModule = mcpModuleApplicator.apply(McpModule.builder());

        ImmutableList.Builder<com.google.inject.Module> modules = ImmutableList.<Module>builder()
                .add(mcpModule)
                .add(binder -> httpClientBinder(binder).bindHttpClient("test", ForTest.class))
                .add(binder -> binder.bind(SleepToolController.class).toInstance(SleepToolController.instance()))
                .add(new NodeModule())
                .add(new TestingHttpServerModule("testing"))
                .add(new JaxrsModule())
                .add(new JsonModule());

        additionalModule.ifPresent(modules::add);

        ImmutableMap.Builder<String, String> serverProperties = ImmutableMap.<String, String>builder()
                .put("node.environment", "testing")
                .put("mcp.resource-subscription.cache-period", "1ms")
                .put("http-server.implementation", httpServerImplementation)
                .putAll(properties);

        injector = new Bootstrap(modules.build())
                .doNotInitializeLogging()
                .setRequiredConfigurationProperties(serverProperties.buildKeepingLast())
                .quiet()
                .initialize();
    }

    public Injector injector()
    {
        return injector;
    }

    public HttpClient httpClient()
    {
        return injector.getInstance(Key.get(HttpClient.class, ForTest.class));
    }

    @Override
    public void close()
    {
        injector.getInstance(LifeCycleManager.class).stop();
    }
}
