package io.airlift.api.binding;

import io.airlift.api.builders.ApiBuilder;
import io.airlift.api.model.ModelMethod;
import io.airlift.api.model.ModelServices;
import io.airlift.api.servertests.filters.FilterService;
import io.airlift.api.servertests.filters.Thing;
import io.airlift.api.servertests.filters.ThingId;
import io.airlift.jaxrs.netty.InMemoryJaxrsDispatcher;
import io.airlift.jaxrs.netty.routing.ProgrammaticRoute;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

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

        InMemoryJaxrsDispatcher dispatcher = new InMemoryJaxrsDispatcher(
                URI.create("http://localhost:8080/"),
                JsonMapper.builder().build(),
                List.of(methodFilter, route));

        InMemoryJaxrsDispatcher.DispatchResult result = dispatcher.dispatch(
                "GET",
                URI.create("http://localhost:8080/public/api/v1/thing"),
                Map.of(),
                new byte[0]);

        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(requestFilterCalls.get()).isEqualTo(1);
        assertThat(responseFilterCalls.get()).isEqualTo(1);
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
