package io.airlift.jaxrs.spi;

import com.google.inject.Module;

import java.lang.annotation.Annotation;
import java.util.Optional;

public interface JaxrsBackendModuleProvider
{
    Optional<Module> createModule(Optional<Class<? extends Annotation>> qualifier);
}
