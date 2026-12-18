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
package io.airlift.jaxrs.programmatic;

import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.TypeLiteral;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.Request;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.jaxrs.JaxrsBinder;
import io.airlift.jaxrs.JaxrsModule;
import io.airlift.jaxrs.JsonError;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.ProgrammaticRoute;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.json.JsonModule;
import io.airlift.node.testing.TestingNodeModule;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.List;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON_TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestProgrammaticResource
{
    private static final TypeLiteral<TypeLiteralResource> TYPE_LITERAL_RESOURCE = new TypeLiteral<>() {};

    public String getResult()
    {
        return "dummy";
    }

    @Test
    public void testProgrammaticResourceBinding()
            throws NoSuchMethodException
    {
        Method getResultMethod = getClass().getMethod("getResult");
        ProgrammaticRoute route = ProgrammaticRoute.builder("/foo/bar", "GET", this, getResultMethod).build();

        Module module = binder -> jaxrsBinder(binder).bind(ProgrammaticRoute.class, () -> route);
        Injector injector = new Bootstrap(
                module,
                new JaxrsModule(),
                new JaxrsModule(Secondary.class),
                new JsonModule())
                .quiet()
                .initialize();
        JaxrsRouter router = injector.getInstance(JaxrsRouter.class);

        List<ResourceMethodInvoker> foundMethods = router.getRegisteredInvokers().stream()
                .filter(invoker -> invoker.getPathTemplate().getTemplate().equals("/foo/bar"))
                .collect(toImmutableList());
        assertThat(foundMethods).hasSize(1);
        ResourceMethodInvoker foundMethod = foundMethods.getFirst();
        assertThat(foundMethod.getMethod()).isEqualTo(getResultMethod);
        assertThat(foundMethod.getResourceInstance().getClass()).isEqualTo(getClass());

        JaxrsRouter secondaryRouter = injector.getInstance(Key.get(JaxrsRouter.class, Secondary.class));
        assertThat(secondaryRouter.getRegisteredInvokers()).isEmpty();
    }

    @Test
    public void testTypeLiteralResourceBindingCanBeQualified()
    {
        Injector injector = new Bootstrap(
                binder -> {
                    jaxrsBinder(binder, Primary.class).bind(TYPE_LITERAL_RESOURCE);
                    jaxrsBinder(binder, Secondary.class).bind(TYPE_LITERAL_RESOURCE);
                },
                new JaxrsModule(Primary.class),
                new JaxrsModule(Secondary.class),
                new JsonModule())
                .quiet()
                .initialize();

        try {
            assertThat(injector.getInstance(Key.get(JaxrsRouter.class, Primary.class)).getRegisteredResourceClasses()).contains(TypeLiteralResource.class);
            assertThat(injector.getInstance(Key.get(JaxrsRouter.class, Secondary.class)).getRegisteredResourceClasses()).contains(TypeLiteralResource.class);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testJsonParsingExceptionMapper(boolean useMapper)
    {
        Injector injector = new Bootstrap(
                binder -> {
                    JaxrsBinder jaxrsBinder = jaxrsBinder(binder);
                    if (!useMapper) {
                        jaxrsBinder.disableJsonExceptionMapper();
                    }
                    jaxrsBinder.bind(ResourceWithBadJson.class);
                },
                new TestingNodeModule(),
                new JaxrsModule(),
                new JsonModule(),
                new TestingHttpServerModule(getClass().getName()))
                .quiet()
                .doNotInitializeLogging()
                .initialize();

        URI baseUri = injector.getInstance(TestingHttpServer.class).getBaseUrl();
        try (JettyHttpClient client = new JettyHttpClient(new HttpClientConfig())) {
            Request request = preparePost().setUri(baseUri)
                    .setHeader(CONTENT_TYPE, "application/json")
                    .setBodyGenerator(createStaticBodyGenerator("this ain't json", UTF_8))
                    .build();

            StringResponse response = client.execute(request, createStringResponseHandler());

            if (useMapper) {
                assertThat(response.getStatusCode()).isEqualTo(400);
                assertThat(response.getHeader(CONTENT_TYPE)).hasValue(APPLICATION_JSON_TYPE.toString());
                JsonError error = JsonError.codec().fromJson(response.getBody());
                assertThat(error.message()).startsWith("Unrecognized token 'this'");
                assertThat(error.code()).isEqualTo("JSON_PARSING_ERROR");
            }
            else {
                assertThat(response.getStatusCode()).isEqualTo(500);
            }
        }

        injector.getInstance(LifeCycleManager.class).stop();
    }

    @Path("/typeLiteral")
    public static class TypeLiteralResource
    {
        @GET
        public String get()
        {
            return "ok";
        }
    }

    @BindingAnnotation
    @Retention(RUNTIME)
    private @interface Primary {}

    @BindingAnnotation
    @Retention(RUNTIME)
    private @interface Secondary {}
}
