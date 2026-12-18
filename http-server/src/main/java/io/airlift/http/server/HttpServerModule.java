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
package io.airlift.http.server;

import com.google.inject.Binder;
import io.airlift.configuration.AbstractConfigurationAwareModule;
import io.airlift.discovery.client.AnnouncementHttpServerInfo;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.netty.NettyHttpHandlerFactory;
import io.airlift.http.server.tracing.TracingServletFilter;
import io.netty.handler.ssl.SslContext;
import jakarta.annotation.Nullable;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.inject.Scopes.SINGLETON;
import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.configuration.ConfigBinder.configBinder;
import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;
import static org.weakref.jmx.guice.ExportBinder.newExporter;

/**
 * Provides a fully configured instance of a Netty-backed HTTP server,
 * ready to use with Guice.
 */
public class HttpServerModule
        extends AbstractConfigurationAwareModule
{
    private final String name;
    private final Optional<Class<? extends Annotation>> qualifier;
    private final @Nullable String configPrefix;

    public HttpServerModule(String name, Optional<Class<? extends Annotation>> qualifier, @Nullable String configPrefix)
    {
        this.name = requireNonNull(name, "name is null");
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
        this.configPrefix = configPrefix;

        if (this.qualifier.isPresent()) {
            checkArgument(this.configPrefix != null, "qualifier is present but configPrefix is null");
        }
    }

    public HttpServerModule(String name, Class<? extends Annotation> qualifier, @Nullable String configPrefix)
    {
        this(name, Optional.of(requireNonNull(qualifier, "qualifier is null")), configPrefix);
    }

    public HttpServerModule()
    {
        this("http-server", Optional.empty(), null);
    }

    @Override
    protected void setup(Binder binder)
    {
        binder.bind(qualifiedKey(qualifier, HttpServer.class))
                .toProvider(new HttpServerProvider(name, qualifier))
                .in(SINGLETON);
        newOptionalBinder(binder, qualifiedKey(qualifier, ClientCertificate.class)).setDefault().toInstance(ClientCertificate.NONE);
        newExporter(binder).export(qualifiedKey(qualifier, HttpServer.class)).withGeneratedName();
        newSetBinder(binder, qualifiedKey(qualifier, ServerFeature.class));
        newSetBinder(binder, qualifiedKey(qualifier, Filter.class)).addBinding()
                .to(TracingServletFilter.class)
                .in(SINGLETON);
        newSetBinder(binder, qualifiedKey(qualifier, HttpResourceBinding.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, Servlet.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, NettyHttpHandlerFactory.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, SslContext.class));
        configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpServerConfig.class), HttpServerConfig.class, configPrefix);
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpConfig.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpsConfig.class));

        binder.bind(qualifiedKey(qualifier, AnnouncementHttpServerInfo.class))
                .toProvider(new AnnouncementHttpServerInfoProvider(qualifier))
                .in(SINGLETON);

        binder.bind(qualifiedKey(qualifier, HttpServerInfo.class))
                .toProvider(new HttpServerInfoProvider(qualifier))
                .in(SINGLETON);

        HttpServerConfig config = buildConfigObject(qualifiedKey(qualifier, HttpServerConfig.class), HttpServerConfig.class, configPrefix);
        if (config.isHttpEnabled()) {
            configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpConfig.class), HttpConfig.class, configPrefix);
        }
        if (config.isHttpsEnabled()) {
            configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpsConfig.class), HttpsConfig.class, configPrefix);
        }
    }
}
