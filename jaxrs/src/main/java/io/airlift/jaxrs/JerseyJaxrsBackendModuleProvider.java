package io.airlift.jaxrs;

import com.google.inject.Module;
import io.airlift.jaxrs.spi.JaxrsBackendModuleProvider;

import java.lang.annotation.Annotation;
import java.util.Optional;

public final class JerseyJaxrsBackendModuleProvider
        implements JaxrsBackendModuleProvider
{
    @Override
    public Optional<Module> createModule(Optional<Class<? extends Annotation>> qualifier)
    {
        if (!isClassPresent("io.airlift.http.server.jetty.JettyServletFactory")) {
            return Optional.empty();
        }
        return Optional.of(new JerseyJaxrsModule(qualifier));
    }

    private static boolean isClassPresent(String className)
    {
        try {
            Class.forName(className, false, JerseyJaxrsBackendModuleProvider.class.getClassLoader());
            return true;
        }
        catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
