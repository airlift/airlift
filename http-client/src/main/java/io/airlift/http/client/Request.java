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
package io.airlift.http.client;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.opentelemetry.api.trace.SpanBuilder;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.http.client.ResponseHandlerUtils.sanitizeUri;
import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

public final class Request
{
    private final Optional<HttpVersion> httpVersion;
    private final URI uri;
    private final String method;
    private final ListMultimap<HeaderName, String> headers = MultimapBuilder.hashKeys().arrayListValues().build();
    private final Set<HeaderName> credentialHeaders;
    private final Optional<Duration> requestTimeout;
    private final Optional<Duration> idleTimeout;
    private final BodyGenerator bodyGenerator;
    private final Optional<DataSize> maxResponseContentLength;
    private final Optional<SpanBuilder> spanBuilder;
    private final boolean followRedirects;

    private Request(
            Optional<HttpVersion> httpVersion,
            URI uri,
            String method,
            ListMultimap<HeaderName, String> headers,
            Set<HeaderName> credentialHeaders,
            Optional<Duration> requestTimeout,
            Optional<Duration> idleTimeout,
            BodyGenerator bodyGenerator,
            Optional<DataSize> maxResponseContentLength,
            Optional<SpanBuilder> spanBuilder,
            boolean followRedirects)
    {
        requireNonNull(uri, "uri is null");
        checkArgument(uri.getHost() != null, "uri does not have a host: %s", uri);
        checkArgument(uri.getScheme() != null, "uri does not have a scheme: %s", uri);
        String scheme = uri.getScheme().toLowerCase(ENGLISH);
        checkArgument("http".equals(scheme) || "https".equals(scheme), "uri scheme must be http or https: %s", uri);
        requireNonNull(method, "method is null");

        this.httpVersion = requireNonNull(httpVersion, "httpVersion is null");
        this.uri = validateUri(uri);
        this.method = method.toUpperCase(ENGLISH);
        this.headers.putAll(headers);
        this.credentialHeaders = ImmutableSet.copyOf(credentialHeaders);
        this.requestTimeout = requireNonNull(requestTimeout, "requestTimeout is null");
        this.idleTimeout = requireNonNull(idleTimeout, "idleTimeout is null");
        this.bodyGenerator = bodyGenerator;
        this.maxResponseContentLength = requireNonNull(maxResponseContentLength, "maxResponseContentLength is null");
        this.spanBuilder = requireNonNull(spanBuilder, "spanBuilder is null");
        this.followRedirects = followRedirects;
    }

    public static Request.Builder builder()
    {
        return new Builder();
    }

    public Optional<HttpVersion> getHttpVersion()
    {
        return httpVersion;
    }

    public URI getUri()
    {
        return uri;
    }

    public String getMethod()
    {
        return method;
    }

    /**
     * @deprecated Use {@link #getHeader(HeaderName)} instead
     */
    @Deprecated
    public String getHeader(String name)
    {
        return getHeader(HeaderName.of(name));
    }

    public String getHeader(HeaderName name)
    {
        List<String> values = headers.get(name);
        if (!values.isEmpty()) {
            return values.getFirst();
        }
        return null;
    }

    public ListMultimap<HeaderName, String> getHeaders()
    {
        return headers;
    }

    public Set<HeaderName> getCredentialHeaders()
    {
        return credentialHeaders;
    }

    public Optional<Duration> getRequestTimeout()
    {
        return requestTimeout;
    }

    public Optional<Duration> getIdleTimeout()
    {
        return idleTimeout;
    }

    public Optional<DataSize> getMaxResponseContentLength()
    {
        return maxResponseContentLength;
    }

    public BodyGenerator getBodyGenerator()
    {
        return bodyGenerator;
    }

    public Optional<SpanBuilder> getSpanBuilder()
    {
        return spanBuilder;
    }

    public boolean isFollowRedirects()
    {
        return followRedirects;
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .add("version", httpVersion.map(HttpVersion::name).orElse("unspecified"))
                .add("uri", sanitizeUri(uri))
                .add("method", method)
                .add("headers", headers.keySet())
                .add("credentialHeaders", credentialHeaders)
                .add("timeout", requestTimeout.orElse(null))
                .add("idleTimeout", idleTimeout.orElse(null))
                .add("maxResponseContentLength", maxResponseContentLength)
                .add("bodyGenerator", bodyGenerator)
                .add("spanBuilder", spanBuilder.isPresent() ? "present" : "empty")
                .add("followRedirects", followRedirects)
                .toString();
    }

    @Override
    public boolean equals(Object o)
    {
        if (!(o instanceof Request r)) {
            return false;
        }
        return Objects.equals(httpVersion, r.httpVersion) &&
                Objects.equals(uri, r.uri) &&
                Objects.equals(method, r.method) &&
                Objects.equals(headers, r.headers) &&
                Objects.equals(credentialHeaders, r.credentialHeaders) &&
                Objects.equals(requestTimeout, r.requestTimeout) &&
                Objects.equals(idleTimeout, r.idleTimeout) &&
                Objects.equals(maxResponseContentLength, r.maxResponseContentLength) &&
                Objects.equals(bodyGenerator, r.bodyGenerator) &&
                Objects.equals(spanBuilder, r.spanBuilder) &&
                followRedirects == r.followRedirects;
    }

    @Override
    public int hashCode()
    {
        return Objects.hash(
                httpVersion,
                uri,
                method,
                headers,
                credentialHeaders,
                requestTimeout,
                idleTimeout,
                maxResponseContentLength,
                bodyGenerator,
                spanBuilder,
                followRedirects);
    }

    public static final class Builder
    {
        public static Builder prepareHead()
        {
            return new Builder().setMethod("HEAD");
        }

        public static Builder prepareGet()
        {
            return new Builder().setMethod("GET");
        }

        public static Builder preparePost()
        {
            return new Builder().setMethod("POST");
        }

        public static Builder preparePut()
        {
            return new Builder().setMethod("PUT");
        }

        public static Builder prepareDelete()
        {
            return new Builder().setMethod("DELETE");
        }

        public static Builder preparePatch()
        {
            return new Builder().setMethod("PATCH");
        }

        public static Builder prepareOptions()
        {
            return new Builder().setMethod("OPTIONS");
        }

        public static Builder prepareQuery()
        {
            return new Builder().setMethod("QUERY");
        }

        public static Builder fromRequest(Request request)
        {
            Builder builder = new Builder()
                    .setUri(request.getUri())
                    .setMethod(request.getMethod())
                    .addHeaders(request.getHeaders())
                    .setBodyGenerator(request.getBodyGenerator())
                    .setSpanBuilder(request.getSpanBuilder().orElse(null))
                    .setFollowRedirects(request.isFollowRedirects())
                    .setVersion(request.getHttpVersion().orElse(null));

            request.getRequestTimeout().ifPresent(builder::setRequestTimeout);
            request.getIdleTimeout().ifPresent(builder::setIdleTimeout);
            request.getMaxResponseContentLength().ifPresent(builder::setMaxResponseContentLength);
            builder.credentialHeaders.addAll(request.getCredentialHeaders());

            return builder;
        }

        private URI uri;
        private String method;
        private final ListMultimap<HeaderName, String> headers = ArrayListMultimap.create();
        private final Set<HeaderName> credentialHeaders = new HashSet<>();
        private BodyGenerator bodyGenerator;
        private SpanBuilder spanBuilder;
        private Optional<HttpVersion> version = Optional.empty();
        private boolean followRedirects = true;
        private Optional<Duration> requestTimeout = Optional.empty();
        private Optional<Duration> idleTimeout = Optional.empty();
        private Optional<DataSize> maxResponseContentLength = Optional.empty();

        @CanIgnoreReturnValue
        public Builder setUri(URI uri)
        {
            this.uri = validateUri(uri);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setMethod(String method)
        {
            this.method = method;
            return this;
        }

        /**
         * @deprecated Use {@link #setHeader(HeaderName, String)} instead.
         */
        @CanIgnoreReturnValue
        @Deprecated
        public Builder setHeader(String name, String value)
        {
            HeaderName headerName = HeaderName.of(name);
            this.headers.removeAll(headerName);
            this.headers.put(headerName, value);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setHeader(HeaderName name, String value)
        {
            this.headers.removeAll(name);
            this.headers.put(name, value);
            return this;
        }

        /**
         * @deprecated Use {@link #addHeader(HeaderName, String)} instead
         */
        @Deprecated
        @CanIgnoreReturnValue
        public Builder addHeader(String name, String value)
        {
            this.headers.put(HeaderName.of(name), value);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder addHeader(HeaderName name, String value)
        {
            this.headers.put(name, value);
            return this;
        }

        /**
         * Sets a header that carries a credential, such as an API key. When {@code JettyHttpClient} follows
         * a redirect, it compares the redirect target with the request it replaces and sends the header again
         * only if both have the same scheme, host and port. Once a redirect changes the origin, the header stays
         * dropped for the rest of the redirect chain, even if a later redirect returns to the original origin.
         */
        @CanIgnoreReturnValue
        public Builder setCredentialHeader(HeaderName name, String value)
        {
            setHeader(name, value);
            credentialHeaders.add(name);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder addHeaders(Multimap<HeaderName, String> headers)
        {
            this.headers.putAll(headers);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setBodyGenerator(BodyGenerator bodyGenerator)
        {
            this.bodyGenerator = bodyGenerator;
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setSpanBuilder(SpanBuilder spanBuilder)
        {
            this.spanBuilder = spanBuilder;
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setFollowRedirects(boolean followRedirects)
        {
            this.followRedirects = followRedirects;
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setVersion(HttpVersion version)
        {
            this.version = Optional.ofNullable(version);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setRequestTimeout(Duration timeout)
        {
            this.requestTimeout = Optional.ofNullable(timeout);
            return this;
        }

        @CanIgnoreReturnValue
        public Builder setIdleTimeout(Duration timeout)
        {
            this.idleTimeout = Optional.ofNullable(timeout);
            return this;
        }

        /**
         * @deprecated Use {@link #setMaxResponseContentLength(DataSize)} instead
         */
        @Deprecated
        @CanIgnoreReturnValue
        public Builder setMaxContentLength(DataSize maxContentLength)
        {
            return this.setMaxResponseContentLength(maxContentLength);
        }

        @CanIgnoreReturnValue
        public Builder setMaxResponseContentLength(DataSize maxResponseContentLength)
        {
            this.maxResponseContentLength = Optional.ofNullable(maxResponseContentLength);
            return this;
        }

        public Request build()
        {
            return new Request(
                    version,
                    uri,
                    method,
                    headers,
                    credentialHeaders,
                    requestTimeout,
                    idleTimeout,
                    bodyGenerator,
                    maxResponseContentLength,
                    Optional.ofNullable(spanBuilder),
                    followRedirects);
        }
    }

    private static URI validateUri(URI uri)
    {
        checkArgument(uri.getPort() != 0, "Cannot make requests to HTTP port 0");
        return uri;
    }
}
