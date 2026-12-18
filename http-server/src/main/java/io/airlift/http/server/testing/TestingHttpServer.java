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
package io.airlift.http.server.testing;

import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.ServerFeature;
import io.airlift.http.server.netty.NettyHttpHandlerFactory;
import io.airlift.node.NodeInfo;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.Set;

public class TestingHttpServer
        extends HttpServer
{
    private final HttpServerInfo httpServerInfo;

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Servlet servlet)
            throws IOException
    {
        this(name, httpServerInfo, nodeInfo, config, servlet, ServerFeature.builder().build());
    }

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Servlet servlet,
            Set<ServerFeature> serverFeatures)
            throws IOException
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                Optional.of(new HttpConfig()),
                Optional.empty(),
                servlet,
                ImmutableSet.of(),
                ImmutableSet.of(),
                serverFeatures,
                ClientCertificate.NONE);
    }

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Servlet servlet,
            Set<Filter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate)
            throws IOException
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                httpConfig,
                httpsConfig,
                Optional.of(servlet),
                Optional.empty(),
                filters,
                resources,
                serverFeatures,
                clientCertificate);
    }

    @Inject
    public TestingHttpServer(
            @ForTestingServer String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Optional<Servlet> servlet,
            Optional<NettyHttpHandlerFactory> handlerFactory,
            Set<Filter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate)
            throws IOException
    {
        super(name,
                httpServerInfo,
                nodeInfo,
                config.setLogEnabled(false),
                httpConfig,
                httpsConfig,
                servlet,
                handlerFactory,
                ImmutableSet.copyOf(filters),
                ImmutableSet.copyOf(resources),
                serverFeatures,
                clientCertificate,
                Optional.empty(),
                Optional.empty());
        this.httpServerInfo = httpServerInfo;
    }

    public URI getBaseUrl()
    {
        return httpServerInfo.getHttpUri();
    }

    public int getPort()
    {
        return httpServerInfo.getHttpUri().getPort();
    }

    public HttpServerInfo getHttpServerInfo()
    {
        return httpServerInfo;
    }
}
