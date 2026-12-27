package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.ForwardedHeaders;
import io.airlift.http.server.netty.NettyHandlerConfig;
import io.airlift.http.server.netty.NettyHttpRequest;
import io.airlift.http.server.netty.NettyResponseCompressor;
import io.airlift.jaxrs.ByteBufferListEntity;
import io.airlift.jaxrs.JaxRsJsonMapper;
import io.airlift.jaxrs.JsonParsingExceptionMapper;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.PathTemplate;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import jakarta.annotation.Priority;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestNettyJaxrsComponents
{
    @Test
    void testNettyUriInfoPreservesPlusInPaths()
    {
        NettyUriInfo uriInfo = new NettyUriInfo(
                URI.create("http://localhost:8080/"),
                "/a+b/hello%20world/c%2Bd",
                null,
                Map.of("id", "foo+bar%20baz"),
                "/{id}",
                null);

        assertThat(uriInfo.getPath(true)).isEqualTo("a+b/hello world/c+d");
        assertThat(uriInfo.getPathSegments(true))
                .extracting(s -> s.getPath())
                .containsExactly("a+b", "hello world", "c+d");
        assertThat(uriInfo.getPathParameters(true).getFirst("id")).isEqualTo("foo+bar baz");
    }

    @Test
    void testPathInfoNormalizesAndRejectsTraversal()
    {
        assertThat(NettyHttpRequest.normalizePathInfo("/ui/./sub/../index.html")).isEqualTo("/ui/index.html");
        assertThat(NettyHttpRequest.normalizePathInfo("/ui/../other.txt")).isEqualTo("/other.txt");
        assertThat(NettyHttpRequest.normalizePathInfo("/ui/../../secret")).isNull();
        assertThat(NettyHttpRequest.normalizePathInfo("/%2e%2e/secret")).isNull();
        assertThat(NettyHttpRequest.normalizePathInfo("/ui\\secret")).isNull();
    }

    @Test
    void testNettyHttpHeadersCookieParsing()
    {
        HttpHeaders raw = new DefaultHttpHeaders();
        raw.add(HttpHeaderNames.COOKIE, "a=1; b=\"two\"");
        Map<String, Cookie> cookies = new NettyHttpHeaders(raw).getCookies();
        assertThat(cookies).containsKeys("a", "b");
        assertThat(cookies.get("a").getValue()).isEqualTo("1");
        assertThat(cookies.get("b").getValue()).isEqualTo("two");
    }

    @Test
    void testProviderRegistryRejectsUnsupportedJaxrsComponents()
    {
        JsonMapper mapper = JsonMapper.builder().build();
        ParamConverterProvider paramConverterProvider = new ParamConverterProvider()
        {
            @Override
            public <T> ParamConverter<T> getConverter(Class<T> rawType, Type genericType, Annotation[] annotations)
            {
                return null;
            }
        };
        ReaderInterceptor readerInterceptor = ReaderInterceptorContext::proceed;
        ContextResolver<String> contextResolver = _ -> "ctx";

        assertThatThrownBy(() -> ProviderRegistry.fromComponents(mapper, List.of(paramConverterProvider)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ParamConverterProvider");
        assertThatThrownBy(() -> ProviderRegistry.fromComponents(mapper, List.of(readerInterceptor)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ReaderInterceptor");
        assertThatThrownBy(() -> ProviderRegistry.fromComponents(mapper, List.of(contextResolver)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ContextResolver");
    }

    @Test
    void testProviderRegistryCachesMessageBodyWriterLookups()
    {
        AtomicInteger isWriteableCalls = new AtomicInteger();
        MessageBodyWriter<String> countingWriter = new MessageBodyWriter<>()
        {
            @Override
            public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType)
            {
                isWriteableCalls.incrementAndGet();
                return type == String.class;
            }

            @Override
            public void writeTo(String s, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType, MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream) {}
        };

        ProviderRegistry registry = new ProviderRegistry(
                JsonMapper.builder().build(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(countingWriter));

        Annotation[] empty = new Annotation[0];
        assertThat(registry.findSpecificMessageBodyWriter(String.class, String.class, empty, MediaType.TEXT_PLAIN_TYPE)).isSameAs(countingWriter);
        assertThat(registry.findSpecificMessageBodyWriter(String.class, String.class, empty, MediaType.TEXT_PLAIN_TYPE)).isSameAs(countingWriter);
        assertThat(isWriteableCalls.get()).isEqualTo(1);
    }

    @Test
    void testResponseCompressorRespectsNoTransformAlreadyCompressedAndVary()
    {
        NettyResponseCompressor compressor = new NettyResponseCompressor(true, false, false);
        byte[] payload = "a".repeat(256).getBytes(StandardCharsets.UTF_8);

        FullHttpResponse jsonResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK,
                Unpooled.copiedBuffer(payload));
        jsonResp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        FullHttpResponse compressed = compressor.compressIfEligible(Unpooled.EMPTY_BUFFER.alloc(), "gzip; Q = 0.8", jsonResp);
        try {
            assertThat(compressed.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");
            assertThat(compressed.headers().get(HttpHeaderNames.VARY)).isEqualTo("Accept-Encoding");
        }
        finally {
            compressed.release();
        }

        FullHttpResponse noTransform = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK,
                Unpooled.copiedBuffer(payload));
        noTransform.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        noTransform.headers().set(HttpHeaderNames.CACHE_CONTROL, "public, no-transform");
        FullHttpResponse result1 = compressor.compressIfEligible(Unpooled.EMPTY_BUFFER.alloc(), "gzip", noTransform);
        try {
            assertThat(result1.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        }
        finally {
            result1.release();
        }

        FullHttpResponse pngResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK,
                Unpooled.copiedBuffer(payload));
        pngResp.headers().set(HttpHeaderNames.CONTENT_TYPE, "image/png");
        FullHttpResponse result2 = compressor.compressIfEligible(Unpooled.EMPTY_BUFFER.alloc(), "gzip", pngResp);
        try {
            assertThat(result2.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        }
        finally {
            result2.release();
        }
    }

    @Test
    void testWebApplicationExceptionWithEntityBypassesExceptionMapper()
    {
        ExceptionMapper<Throwable> catchAll = new ExceptionMapper<>()
        {
            @Override
            public Response toResponse(Throwable exception)
            {
                return Response.status(599).entity("mapped").build();
            }
        };
        ProviderRegistry registry = new ProviderRegistry(
                JsonMapper.builder().build(),
                List.of(),
                List.of(),
                List.of(catchAll),
                List.of(),
                List.of());

        WebApplicationException withEntity = new WebApplicationException(Response.status(409).entity("conflict-body").build());
        Optional<Response> resolved = JaxrsEntitySerializer.findMappedExceptionResponse(registry, withEntity);
        assertThat(resolved).isPresent();
        assertThat(resolved.orElseThrow().getStatus()).isEqualTo(409);
        assertThat(resolved.orElseThrow().getEntity()).isEqualTo("conflict-body");

        WebApplicationException withoutEntity = new WebApplicationException(Response.status(409).build());
        Optional<Response> mapped = JaxrsEntitySerializer.findMappedExceptionResponse(registry, withoutEntity);
        assertThat(mapped).isPresent();
        assertThat(mapped.orElseThrow().getStatus()).isEqualTo(599);
    }

    @Test
    void testBeanParamAndStringEntityPrecedence()
            throws Exception
    {
        JsonMapper jsonMapper = JsonMapper.builder().build();
        List<Object> components = List.of(
                new JaxRsJsonMapper(jsonMapper),
                new JsonParsingExceptionMapper(),
                new StatementLikeResource());

        // Plain SQL body with no Content-Type (Trino CLI pattern)
        DispatchResult noCt = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement",
                Map.of("X-Forwarded-Prefix", List.of("/proxy")),
                "use tpch.sf10;".getBytes(StandardCharsets.UTF_8));
        assertThat(noCt.statusCode()).isEqualTo(200);
        assertThat(new String(noCt.body(), StandardCharsets.UTF_8))
                .isEqualTo("stmt=use tpch.sf10;|next=http://localhost:8080/proxy/v1/statement/queued/1");

        // Plain SQL body with Content-Type: text/plain; charset=ISO-8859-1
        DispatchResult latin1 = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement",
                Map.of("Content-Type", List.of("text/plain; charset=ISO-8859-1")),
                "caf\u00e9".getBytes(StandardCharsets.ISO_8859_1));
        assertThat(latin1.statusCode()).isEqualTo(200);
        assertThat(new String(latin1.body(), StandardCharsets.UTF_8))
                .isEqualTo("stmt=caf\u00e9|next=http://localhost:8080/v1/statement/queued/1");

        // String entity with Content-Type: application/json must NOT be JSON-unquoted by JaxRsJsonMapper
        DispatchResult jsonCt = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement",
                Map.of("Content-Type", List.of("application/json")),
                "use tpch.sf10;".getBytes(StandardCharsets.UTF_8));
        assertThat(jsonCt.statusCode()).isEqualTo(200);
        assertThat(new String(jsonCt.body(), StandardCharsets.UTF_8))
                .isEqualTo("stmt=use tpch.sf10;|next=http://localhost:8080/v1/statement/queued/1");

        // @BeanParam with fields, setters, defaults, and nested @BeanParam
        DispatchResult fieldsAndSetters = dispatch(
                jsonMapper,
                components,
                "GET",
                "/v1/statement/bean?q=hello",
                Map.of("X-Custom", List.of("hdr-val")),
                new byte[0]);
        assertThat(fieldsAndSetters.statusCode()).isEqualTo(200);
        assertThat(new String(fieldsAndSetters.body(), StandardCharsets.UTF_8))
                .isEqualTo("q=hello|hdr=hdr-val|def=fallback|nested=http://localhost:8080/v1/statement/queued/1");

        // Boxed Void return returns 204
        DispatchResult boxedVoid = dispatch(
                jsonMapper,
                components,
                "GET",
                "/v1/statement/void",
                Map.of(),
                new byte[0]);
        assertThat(boxedVoid.statusCode()).isEqualTo(204);

        // POJO entity with valid JSON succeeds; invalid JSON returns 400; non-JSON returns 415
        DispatchResult validPojo = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement/pojo",
                Map.of("Content-Type", List.of("application/json")),
                "{\"name\":\"trino\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(validPojo.statusCode()).isEqualTo(200);
        assertThat(new String(validPojo.body(), StandardCharsets.UTF_8)).isEqualTo("pojo:trino");

        DispatchResult badJsonPojo = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement/pojo",
                Map.of("Content-Type", List.of("application/json")),
                "not-json".getBytes(StandardCharsets.UTF_8));
        assertThat(badJsonPojo.statusCode()).isEqualTo(400);

        DispatchResult textPojo = dispatch(
                jsonMapper,
                components,
                "POST",
                "/v1/statement/pojo",
                Map.of("Content-Type", List.of("text/plain")),
                "hello".getBytes(StandardCharsets.UTF_8));
        assertThat(textPojo.statusCode()).isEqualTo(415);
    }

    @Test
    void testBeanParamAndEntityFailFastValidation()
    {
        JsonMapper jsonMapper = JsonMapper.builder().build();
        assertThatThrownBy(() -> JaxrsRouter.fromComponents(jsonMapper, List.of(new MultipleEntityResource())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("multiple entity parameters");
        assertThatThrownBy(() -> JaxrsRouter.fromComponents(jsonMapper, List.of(new CyclicBeanResource())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cyclic @BeanParam");
    }

    @Test
    void testMessageBodyReaderConsumesAnnotationFiltering()
    {
        @Consumes("application/vnd.custom")
        class CustomReader
                implements MessageBodyReader<Object>
        {
            @Override
            public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType)
            {
                return true;
            }

            @Override
            public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations, MediaType mediaType, MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            {
                return "custom";
            }
        }

        ProviderRegistry registry = new ProviderRegistry(
                JsonMapper.builder().build(),
                List.of(),
                List.of(),
                List.of(),
                List.of(new CustomReader()),
                List.of());
        assertThat(registry.findMessageBodyReader(String.class, String.class, new Annotation[0], MediaType.valueOf("application/vnd.custom")))
                .isNotNull();
        assertThat(registry.findMessageBodyReader(String.class, String.class, new Annotation[0], MediaType.TEXT_PLAIN_TYPE))
                .isNull();
    }

    @Test
    void testPreconditionsForwardedCompressorAndRoutingEdgeCases()
    {
        HttpHeaders condHeaders = new DefaultHttpHeaders();
        condHeaders.set("If-Match", "\"b\"");
        condHeaders.set("If-None-Match", "\"a\"");
        NettyContainerRequestContext condCtx = new NettyContainerRequestContext(
                "GET",
                new NettyUriInfo(URI.create("http://localhost/"), "/x", null, Map.of(), null, null),
                new NettyHttpHeaders(condHeaders),
                Unpooled.EMPTY_BUFFER,
                new NettySecurityContext(false));
        assertThat(condCtx.evaluatePreconditions(new EntityTag("a")).build().getStatus()).isEqualTo(412);

        HttpHeaders listHeaders = new DefaultHttpHeaders();
        listHeaders.set("If-Match", "\"a\", \"b\"");
        NettyContainerRequestContext listCtx = new NettyContainerRequestContext(
                "GET",
                new NettyUriInfo(URI.create("http://localhost/"), "/x", null, Map.of(), null, null),
                new NettyHttpHeaders(listHeaders),
                Unpooled.EMPTY_BUFFER,
                new NettySecurityContext(false));
        assertThat(listCtx.evaluatePreconditions(new EntityTag("a"))).isNull();

        HttpHeaders mutHeaders = new DefaultHttpHeaders();
        mutHeaders.set("Accept-Language", "en;q=0.1, fr;q=1");
        NettyHttpHeaders jaxrsHeaders = new NettyHttpHeaders(mutHeaders);
        assertThat(jaxrsHeaders.getAcceptableLanguages().getFirst().getLanguage()).isEqualTo("fr");
        jaxrsHeaders.getRequestHeaders().putSingle("Content-Type", "application/json");
        assertThat(jaxrsHeaders.getMediaType()).isEqualTo(MediaType.APPLICATION_JSON_TYPE);

        HttpHeaders fwd = new DefaultHttpHeaders();
        fwd.set("Forwarded", "for=\"[2001:db8::1]:4711\";proto=https;host=\"proxy.example.com:8443\"");
        ForwardedHeaders resolvedFwd = ForwardedHeaders.resolve(fwd, false, ProcessForwardedMode.ACCEPT);
        assertThat(resolvedFwd.scheme()).isEqualTo("https");
        assertThat(resolvedFwd.secure()).isTrue();
        assertThat(resolvedFwd.host()).isEqualTo("proxy.example.com:8443");
        assertThat(resolvedFwd.remoteAddr()).isEqualTo("2001:db8::1");

        NettyResponseCompressor compressor = new NettyResponseCompressor(true, false, false);
        byte[] payload = "compressible text ".repeat(30).getBytes(StandardCharsets.UTF_8);
        FullHttpResponse refusedResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer(payload));
        FullHttpResponse refusedResult = compressor.compressIfEligible(Unpooled.EMPTY_BUFFER.alloc(), "gzip;q=0, *;q=1", refusedResp);
        try {
            assertThat(refusedResult.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        }
        finally {
            refusedResult.release();
        }
        FullHttpResponse etagResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer(payload));
        etagResp.headers().set(HttpHeaderNames.ETAG, "\"v1\"");
        FullHttpResponse etagResult = compressor.compressIfEligible(Unpooled.EMPTY_BUFFER.alloc(), "gzip", etagResp);
        try {
            assertThat(etagResult.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");
            assertThat(etagResult.headers().get(HttpHeaderNames.ETAG)).isEqualTo("W/\"v1\"");
        }
        finally {
            etagResult.release();
        }

        assertThatThrownBy(() -> PathTemplate.parse("/x/{: [0-9]+}", "")).isInstanceOf(IllegalArgumentException.class);
        JsonMapper mapper = JsonMapper.builder().build();
        JaxrsRouter advancedRouter = JaxrsRouter.fromComponents(mapper, List.of(new AdvancedRoutingResource(), new InterfaceImplResource()));

        JaxrsRouter.RouteMatch quantMatch = advancedRouter.match("GET", "/adv/codes/42", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(quantMatch).isInstanceOf(JaxrsRouter.Matched.class);
        assertThat(((JaxrsRouter.Matched) quantMatch).pathParams()).containsEntry("id", "42");

        JaxrsRouter.RouteMatch groupMatch = advancedRouter.match("GET", "/adv/ab-42", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(groupMatch).isInstanceOf(JaxrsRouter.Matched.class);
        assertThat(((JaxrsRouter.Matched) groupMatch).pathParams()).containsEntry("a", "ab").containsEntry("b", "42");

        JaxrsRouter.RouteMatch midSlashMatch = advancedRouter.match("GET", "/adv/files/a/b/meta", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(midSlashMatch).isInstanceOf(JaxrsRouter.Matched.class);
        assertThat(((JaxrsRouter.Matched) midSlashMatch).pathParams()).containsEntry("p", "a/b");

        JaxrsRouter.RouteMatch specMatch = advancedRouter.match("GET", "/adv/a/x/report.json", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(specMatch).isInstanceOf(JaxrsRouter.Matched.class);
        assertThat(((JaxrsRouter.Matched) specMatch).invoker().getMethod().getName()).isEqualTo("report");

        JaxrsRouter.RouteMatch ifaceMatch = advancedRouter.match("GET", "/iface/hello", null, List.of(MediaType.WILDCARD_TYPE));
        assertThat(ifaceMatch).isInstanceOf(JaxrsRouter.Matched.class);

        JaxrsRouter.RouteMatch qZero = advancedRouter.match("GET", "/adv/codes/42", null, List.of(MediaType.valueOf("text/plain;q=0")));
        assertThat(qZero).isInstanceOf(JaxrsRouter.NotAcceptable.class);
    }

    @Test
    void testWriterInterceptorWrappingGzipStreamIsFinished()
            throws Exception
    {
        WriterInterceptor gzipInterceptor = (WriterInterceptorContext context) -> {
            context.setOutputStream(new GZIPOutputStream(context.getOutputStream()));
            context.proceed();
        };
        DispatchResult result = dispatch(
                JsonMapper.builder().build(),
                List.of(gzipInterceptor, new StatementLikeResource()),
                "POST",
                "/v1/statement",
                Map.of(),
                "hello gzip".getBytes(StandardCharsets.UTF_8));
        assertThat(result.statusCode()).isEqualTo(200);
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(result.body()))) {
            assertThat(new String(gzip.readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("stmt=hello gzip|next=http://localhost:8080/v1/statement/queued/1");
        }
    }

    @Test
    void testByteBufferListEntityZeroCopySerialization()
            throws Exception
    {
        ByteBuffer direct = ByteBuffer.allocateDirect(5);
        direct.put("world".getBytes(StandardCharsets.UTF_8));
        direct.flip();
        ByteBufferListEntity entity = new ByteBufferListEntity(List.of(
                ByteBuffer.wrap("hello ".getBytes(StandardCharsets.UTF_8)),
                ByteBuffer.allocate(0),
                direct));
        assertThat(entity.totalBytes()).isEqualTo(11);

        DispatchResult result = dispatch(
                JsonMapper.builder().build(),
                List.of(new ZeroCopyResource(entity)),
                "GET",
                "/v1/zero-copy",
                Map.of(),
                new byte[0]);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(new String(result.body(), StandardCharsets.UTF_8)).isEqualTo("hello world");
        assertThat(result.headers().getAll("Content-Type")).containsExactly("application/octet-stream");
    }

    @Path("/adv")
    public static class AdvancedRoutingResource
    {
        @GET
        @Path("codes/{id:[0-9]{2}}")
        @Produces(MediaType.TEXT_PLAIN)
        public String code(@PathParam("id") String id)
        {
            return id;
        }

        @GET
        @Path("{a:(ab)}-{b:[0-9]+}")
        @Produces(MediaType.TEXT_PLAIN)
        public String groups(@PathParam("a") String a, @PathParam("b") String b)
        {
            return a + ":" + b;
        }

        @GET
        @Path("files/{p:.+}/meta")
        @Produces(MediaType.TEXT_PLAIN)
        public String meta(@PathParam("p") String p)
        {
            return p;
        }

        @GET
        @Path("a/x/{tail}")
        @Produces(MediaType.TEXT_PLAIN)
        public String tail(@PathParam("tail") String tail)
        {
            return tail;
        }

        @GET
        @Path("a/{id}/report.json")
        @Produces(MediaType.TEXT_PLAIN)
        public String report(@PathParam("id") String id)
        {
            return id;
        }
    }

    @Path("/iface")
    public interface ResourceContract
    {
        @GET
        @Path("hello")
        @Produces(MediaType.TEXT_PLAIN)
        String hello();
    }

    public static class InterfaceImplResource
            implements ResourceContract
    {
        @Override
        public String hello()
        {
            return "hi";
        }
    }

    public static class ExternalUriLikeInfo
    {
        private final UriInfo uriInfo;
        private final String prefix;

        public ExternalUriLikeInfo(@Context UriInfo uriInfo, @Context jakarta.ws.rs.core.HttpHeaders httpHeaders)
        {
            this(uriInfo, httpHeaders.getHeaderString("X-Forwarded-Prefix"));
        }

        public ExternalUriLikeInfo(UriInfo uriInfo, String prefix)
        {
            this.uriInfo = uriInfo;
            this.prefix = prefix == null ? "" : prefix;
        }

        public URI absolutePath(String path)
        {
            return uriInfo.getBaseUriBuilder()
                    .replacePath(prefix)
                    .replaceQuery("")
                    .path(path)
                    .build();
        }
    }

    public static class FieldAndSetterBean
    {
        @QueryParam("q")
        private String query;

        @QueryParam("missing")
        @DefaultValue("fallback")
        private String defaulted;

        @BeanParam
        private ExternalUriLikeInfo nested;

        private String header;

        public FieldAndSetterBean() {}

        @HeaderParam("X-Custom")
        public void setHeader(String header)
        {
            this.header = header;
        }
    }

    public record SimplePojo(String name) {}

    @Path("/v1/statement")
    public static class StatementLikeResource
    {
        @POST
        @Produces(MediaType.TEXT_PLAIN)
        public String postStatement(
                String statement,
                @Context jakarta.ws.rs.core.HttpHeaders headers,
                @BeanParam ExternalUriLikeInfo externalUriInfo)
        {
            return "stmt=" + statement + "|next=" + externalUriInfo.absolutePath("/v1/statement/queued/1");
        }

        @GET
        @Path("bean")
        @Produces(MediaType.TEXT_PLAIN)
        public String getBean(@BeanParam FieldAndSetterBean bean)
        {
            return "q=" + bean.query
                    + "|hdr=" + bean.header
                    + "|def=" + bean.defaulted
                    + "|nested=" + bean.nested.absolutePath("/v1/statement/queued/1");
        }

        @GET
        @Path("void")
        public Void getVoid()
        {
            return null;
        }

        @POST
        @Path("pojo")
        @Produces(MediaType.TEXT_PLAIN)
        public String postPojo(SimplePojo pojo)
        {
            return "pojo:" + pojo.name();
        }
    }

    @Path("/v1/invalid-multi")
    public static class MultipleEntityResource
    {
        @POST
        public String post(String first, SimplePojo second)
        {
            return first + second;
        }
    }

    public static class CyclicBean
    {
        @BeanParam
        public CyclicBean self;

        public CyclicBean() {}
    }

    @Path("/v1/zero-copy")
    public static class ZeroCopyResource
    {
        private final ByteBufferListEntity entity;

        public ZeroCopyResource(ByteBufferListEntity entity)
        {
            this.entity = entity;
        }

        @GET
        public Response get()
        {
            return Response.ok(entity).build();
        }
    }

    @Priority(Priorities.AUTHENTICATION)
    interface AuthFilterMarker
            extends ContainerRequestFilter {}

    @Test
    void testPriorityInheritedFromInterface()
            throws Exception
    {
        List<String> order = new ArrayList<>();
        ContainerRequestFilter globalUserFilter = request -> order.add("user:" + request.getProperty("auth"));
        AuthFilterMarker dynamicAuthFilter = request -> {
            request.setProperty("auth", "alice");
            order.add("auth");
        };
        DynamicFeature dynamicFeature = (ResourceInfo _, FeatureContext context) -> context.register(dynamicAuthFilter);

        DispatchResult result = dispatch(
                JsonMapper.builder().build(),
                List.of(globalUserFilter, dynamicFeature, new StatementLikeResource()),
                "GET",
                "/v1/statement/void",
                Map.of(),
                new byte[0]);
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(order).containsExactly("auth", "user:alice");
    }

    private record DispatchResult(int statusCode, HttpHeaders headers, byte[] body) {}

    private static DispatchResult dispatch(
            JsonMapper jsonMapper,
            List<Object> components,
            String method,
            String target,
            Map<String, List<String>> requestHeaders,
            byte[] body)
    {
        JaxrsRouter router = JaxrsRouter.fromComponents(jsonMapper, components);
        NettyHandlerConfig config = new NettyHandlerConfig(
                Runnable::run,
                false,
                List.of(),
                Optional.empty(),
                ProcessForwardedMode.ACCEPT,
                true,
                false,
                false,
                8192,
                32 * 1024,
                null,
                null,
                null);
        EmbeddedChannel channel = new EmbeddedChannel(new NettyJaxrsHandler(router, config));
        try {
            ByteBuf content = body.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body);
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.valueOf(method), target, content);
            request.headers().set(HttpHeaderNames.HOST, "localhost:8080");
            request.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
            requestHeaders.forEach((name, values) -> values.forEach(v -> request.headers().add(name, v)));
            channel.writeInbound(request);
            FullHttpResponse response = channel.readOutbound();
            assertThat(response).isNotNull();
            try {
                byte[] bytes = new byte[response.content().readableBytes()];
                response.content().readBytes(bytes);
                return new DispatchResult(response.status().code(), response.headers(), bytes);
            }
            finally {
                response.release();
            }
        }
        finally {
            channel.finishAndReleaseAll();
        }
    }

    @Path("/v1/invalid-cycle")
    public static class CyclicBeanResource
    {
        @GET
        public String get(@BeanParam CyclicBean bean)
        {
            return bean.toString();
        }
    }
}
