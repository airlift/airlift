package io.airlift.api.binding;

import com.google.inject.Injector;
import io.airlift.api.builders.ApiBuilder;
import io.airlift.api.model.ModelMethod;
import io.airlift.api.model.ModelServices;
import io.airlift.api.servertests.filters.FilterService;
import io.airlift.api.servertests.filters.Thing;
import io.airlift.api.servertests.filters.ThingId;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.jaxrs.JaxrsModule;
import io.airlift.jaxrs.ProgrammaticRoute;
import io.airlift.json.JsonModule;
import io.airlift.node.testing.TestingNodeModule;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static org.assertj.core.api.Assertions.assertThat;

public class TestJaxrsUtil
{
    @Test
    public void testSubclassedApiServiceRunsConfiguredApiFilters()
            throws Exception
    {
        ModelServices modelServices = ApiBuilder.apiBuilder()
                .add(FilterService.class)
                .build()
                .modelServices();

        AtomicInteger requestFilterCalls = new AtomicInteger();
        AtomicInteger responseFilterCalls = new AtomicInteger();
        ContainerRequestFilter requestFilter = _ -> requestFilterCalls.incrementAndGet();
        ContainerResponseFilter responseFilter = (_, _) -> responseFilterCalls.incrementAndGet();

        Predicate<ModelMethod> matchAll = _ -> true;
        JaxrsMethodFilter methodFilter = new JaxrsMethodFilter(
                modelServices,
                Map.of(),
                Map.of(matchAll, requestFilter),
                Map.of(matchAll, responseFilter));

        SubclassedFilterService subclassedInstance = new SubclassedFilterService();
        Method subclassMethod = SubclassedFilterService.class.getMethod("getAllThings");
        ProgrammaticRoute route = ProgrammaticRoute.builder(
                        "/public/api/v1/thing",
                        "GET",
                        subclassedInstance,
                        subclassMethod)
                .produces(MediaType.APPLICATION_JSON_TYPE)
                .build();

        Injector injector = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName()),
                new JsonModule(),
                new JaxrsModule(),
                binder -> {
                    jaxrsBinder(binder).bindInstance(methodFilter);
                    jaxrsBinder(binder).bindInstance(route);
                })
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try (JettyHttpClient client = new JettyHttpClient("test-jaxrs-util", new HttpClientConfig())) {
            TestingHttpServer server = injector.getInstance(TestingHttpServer.class);
            StatusResponse result = client.execute(
                    prepareGet().setUri(server.getBaseUrl().resolve("/public/api/v1/thing")).build(),
                    createStatusResponseHandler());

            assertThat(result.getStatusCode()).isEqualTo(200);
            assertThat(requestFilterCalls.get()).isEqualTo(1);
            assertThat(responseFilterCalls.get()).isEqualTo(1);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    // Simulates a Guice proxy subclass that does not directly declare @ApiService and overrides resource methods
    public static class SubclassedFilterService
            extends FilterService
    {
        @Override
        public Thing getThing(ThingId ignore)
        {
            return super.getThing(ignore);
        }

        @Override
        public List<Thing> getAllThings()
        {
            return super.getAllThings();
        }
    }
}
