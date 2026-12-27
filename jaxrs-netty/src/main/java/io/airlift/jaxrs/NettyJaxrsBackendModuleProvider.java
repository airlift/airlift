package io.airlift.jaxrs;

import com.google.inject.Module;
import io.airlift.jaxrs.spi.JaxrsBackendModuleProvider;

import java.lang.annotation.Annotation;
import java.util.Optional;

public final class NettyJaxrsBackendModuleProvider
        implements JaxrsBackendModuleProvider
{
    @Override
    public Optional<Module> createModule(Optional<Class<? extends Annotation>> qualifier)
    {
        return Optional.of(new NettyJaxrsModule(qualifier));
    }
}
