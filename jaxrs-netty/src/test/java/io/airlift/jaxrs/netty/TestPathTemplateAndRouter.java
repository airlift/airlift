package io.airlift.jaxrs.netty;

import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.MethodNotAllowed;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotAcceptable;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotFound;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.UnsupportedMediaType;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestPathTemplateAndRouter
{
    @Path("/v1/items")
    public static class ItemsResource
    {
        @GET
        @Path("/special")
        @Produces(MediaType.APPLICATION_JSON)
        public String special()
        {
            return "special";
        }

        @GET
        @Path("/{id: \\d+}")
        @Produces(MediaType.APPLICATION_JSON)
        public String numericId(@PathParam("id") int id)
        {
            return "num:" + id;
        }

        @GET
        @Path("/{slug}")
        @Produces(MediaType.TEXT_PLAIN)
        public String slug(@PathParam("slug") String slug)
        {
            return "slug:" + slug;
        }

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public String create(String body)
        {
            return body;
        }

        @GET
        @Path("/files/{path: .+}")
        @Produces(MediaType.TEXT_PLAIN)
        public String files(@PathParam("path") String path)
        {
            return path;
        }
    }

    private static JaxrsRouter createRouter()
    {
        ProviderRegistry providers = new ProviderRegistry(JsonMapper.builder().build(), List.of(), List.of(), List.of(), List.of(), List.of());
        return new JaxrsRouter(List.of(new ItemsResource()), providers);
    }

    @Test
    void testLiteralBeatsRegexAndPlainParam()
    {
        RouteMatch special = createRouter().match("GET", "/v1/items/special", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(special).isInstanceOf(Matched.class);
        assertThat(((Matched) special).invoker().getMethod().getName()).isEqualTo("special");
    }

    @Test
    void testRegexParamBeatsPlainParam()
    {
        RouteMatch num = createRouter().match("GET", "/v1/items/42", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(num).isInstanceOf(Matched.class);
        assertThat(((Matched) num).invoker().getMethod().getName()).isEqualTo("numericId");
        assertThat(((Matched) num).pathParams()).containsEntry("id", "42");
    }

    @Test
    void testPlainParamFallback()
    {
        RouteMatch slug = createRouter().match("GET", "/v1/items/hello-world", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(slug).isInstanceOf(Matched.class);
        assertThat(((Matched) slug).invoker().getMethod().getName()).isEqualTo("slug");
        assertThat(((Matched) slug).pathParams()).containsEntry("slug", "hello-world");
    }

    @Test
    void testCatchAllMultiSegmentRegex()
    {
        RouteMatch file = createRouter().match("GET", "/v1/items/files/a/b/c.txt", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(file).isInstanceOf(Matched.class);
        assertThat(((Matched) file).pathParams()).containsEntry("path", "a/b/c.txt");
    }

    @Test
    void testHeadFallsBackToGet()
    {
        RouteMatch head = createRouter().match("HEAD", "/v1/items/special", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(head).isInstanceOf(Matched.class);
        assertThat(((Matched) head).headFallback()).isTrue();
    }

    @Test
    void testMethodNotAllowedAndContentNegotiationErrors()
    {
        JaxrsRouter router = createRouter();

        RouteMatch mna = router.match("DELETE", "/v1/items/special", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(mna).isInstanceOf(MethodNotAllowed.class);
        assertThat(((MethodNotAllowed) mna).allowedMethods()).contains("GET", "HEAD");

        RouteMatch umt = router.match("POST", "/v1/items", MediaType.TEXT_PLAIN_TYPE, List.of(MediaType.APPLICATION_JSON_TYPE));
        assertThat(umt).isInstanceOf(UnsupportedMediaType.class);

        RouteMatch na = router.match("GET", "/v1/items/special", null, List.of(MediaType.APPLICATION_XML_TYPE));
        assertThat(na).isInstanceOf(NotAcceptable.class);

        RouteMatch nf = router.match("GET", "/v1/unknown", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(nf).isInstanceOf(NotFound.class);
    }
}
