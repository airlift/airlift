/*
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

package io.airlift.jaxrs.testing;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableSet;
import io.airlift.http.client.ByteBufferBodyGenerator;
import io.airlift.http.client.FileBodyGenerator;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.Request;
import io.airlift.http.client.Response;
import io.airlift.http.client.StaticBodyGenerator;
import io.airlift.http.client.StreamingBodyGenerator;
import io.airlift.http.client.testing.TestingHttpClient;
import io.airlift.http.client.testing.TestingResponse;
import io.airlift.jaxrs.netty.InMemoryJaxrsDispatcher;
import io.airlift.jaxrs.netty.InMemoryJaxrsDispatcher.DispatchResult;
import io.airlift.log.Logger;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class JaxrsTestingHttpProcessor
        implements TestingHttpClient.Processor
{
    private static final Logger log = Logger.get(JaxrsTestingHttpProcessor.class);

    private final InMemoryJaxrsDispatcher dispatcher;

    private boolean trace;

    public JaxrsTestingHttpProcessor(URI baseUri, Object... jaxRsSingletons)
    {
        this.dispatcher = new InMemoryJaxrsDispatcher(baseUri, ImmutableSet.copyOf(jaxRsSingletons));
    }

    public JaxrsTestingHttpProcessor setTrace(boolean enabled)
    {
        this.trace = enabled;
        return this;
    }

    @Override
    public Response handle(Request request)
            throws Exception
    {
        Map<String, List<String>> requestHeaders = new LinkedHashMap<>();
        for (Map.Entry<HeaderName, String> entry : request.getHeaders().entries()) {
            requestHeaders.computeIfAbsent(entry.getKey().toString(), _ -> new ArrayList<>()).add(entry.getValue());
        }

        byte[] body = null;
        if (request.getBodyGenerator() != null) {
            body = switch (request.getBodyGenerator()) {
                case StaticBodyGenerator generator -> generator.getBody();
                case ByteBufferBodyGenerator generator -> getBytes(generator.getByteBuffers());
                case FileBodyGenerator generator -> Files.readAllBytes(generator.getPath());
                case StreamingBodyGenerator generator -> {
                    try (InputStream stream = generator.source()) {
                        yield stream.readAllBytes();
                    }
                }
            };
        }

        DispatchResult result;
        try {
            result = dispatcher.dispatch(request.getMethod(), request.getUri(), requestHeaders, body);
        }
        catch (Throwable throwable) {
            if (trace) {
                log.warn(throwable, "%-8s %s -> Exception", request.getMethod(), request.getUri());
            }
            throw throwable;
        }

        ImmutableListMultimap.Builder<HeaderName, String> responseHeaders = ImmutableListMultimap.builder();
        for (Map.Entry<String, List<String>> headerEntry : result.headers().entrySet()) {
            for (String value : headerEntry.getValue()) {
                responseHeaders.put(HeaderName.of(headerEntry.getKey()), value);
            }
        }

        if (trace) {
            log.warn("%-8s %s -> OK", request.getMethod(), request.getUri());
        }
        return new TestingResponse(HttpStatus.fromStatusCode(result.statusCode()), responseHeaders.build(), result.body());
    }

    private static byte[] getBytes(ByteBuffer[] byteBuffers)
            throws Exception
    {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (ByteBuffer byteBuffer : byteBuffers) {
                int savedPosition = byteBuffer.position();
                while (byteBuffer.hasRemaining()) {
                    out.write(byteBuffer.get());
                }
                byteBuffer.position(savedPosition);
            }
            return out.toByteArray();
        }
    }
}
