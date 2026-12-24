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
package io.airlift.jaxrs;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.MapMaker;
import io.airlift.jaxrs.CustomParameterProvider.CustomParameterExtractor;
import org.glassfish.jersey.inject.hk2.AbstractBinder;
import org.glassfish.jersey.internal.inject.Binder;
import org.glassfish.jersey.internal.inject.Providers;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ManagedAsyncExecutor;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.server.model.Invocable;
import org.glassfish.jersey.server.model.Parameter;
import org.glassfish.jersey.server.model.Resource;
import org.glassfish.jersey.server.model.ResourceMethod;
import org.glassfish.jersey.server.spi.internal.ValueParamProvider;
import org.glassfish.jersey.spi.ExecutorServiceProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

public class JaxrsResourceConfig
        extends ResourceConfig
{
    public JaxrsResourceConfig(Set<Object> singletons)
    {
        ImmutableMap.Builder<Class<?>, Object> builder = ImmutableMap.builder();
        List<ProgrammaticRoute> programmaticRoutes = new ArrayList<>();
        List<CustomParameterProvider> customParameterProviders = new ArrayList<>();
        List<ManagedAsyncExecutorProvider> managedAsyncExecutorProviders = new ArrayList<>();

        for (Object singleton : singletons) {
            if (singleton == null) {
                continue;
            }
            if (collectSpecialComponent(singleton, programmaticRoutes, customParameterProviders, managedAsyncExecutorProviders)) {
                continue;
            }
            Class<?> clazz = singleton.getClass();
            if (singleton instanceof Class<?> clazzInstance) {
                register(clazzInstance);
            }
            else if (Providers.isProvider(clazz) || Binder.class.isAssignableFrom(clazz)) {
                // If Jersey supports this component's class (including Binders), register directly, so we can get @Context injections
                register(singleton);
            }
            else if (singleton instanceof Resource resource) {
                registerResources(resource);
            }
            else {
                builder.put(clazz, singleton);
            }
        }

        Map<Class<?>, Object> classToInstance = builder.buildOrThrow();
        registerClasses(classToInstance.keySet());
        register(new SingletonsBinderBridge(classToInstance));

        register(ByteBufferListEntityWriter.class);
        register(UnflushedCloseInterceptor.class);

        if (!programmaticRoutes.isEmpty()) {
            registerProgrammaticRoutes(programmaticRoutes);
        }

        if (!customParameterProviders.isEmpty()) {
            register(new CustomParameterValueParamProvider(customParameterProviders));
        }

        if (!managedAsyncExecutorProviders.isEmpty()) {
            register(new JerseyManagedAsyncExecutorProvider(managedAsyncExecutorProviders.getLast()));
        }
    }

    private static boolean collectSpecialComponent(
            Object component,
            List<ProgrammaticRoute> programmaticRoutes,
            List<CustomParameterProvider> customParameterProviders,
            List<ManagedAsyncExecutorProvider> managedAsyncExecutorProviders)
    {
        if (component instanceof ProgrammaticRoute route) {
            programmaticRoutes.add(route);
            return true;
        }
        if (component instanceof CustomParameterProvider provider) {
            customParameterProviders.add(provider);
            return true;
        }
        if (component instanceof ManagedAsyncExecutorProvider executorProvider) {
            managedAsyncExecutorProviders.add(executorProvider);
            return true;
        }
        if (component instanceof Iterable<?> iterable) {
            boolean matchedAny = false;
            for (Object element : iterable) {
                if (element != null && collectSpecialComponent(element, programmaticRoutes, customParameterProviders, managedAsyncExecutorProviders)) {
                    matchedAny = true;
                }
            }
            return matchedAny;
        }
        return false;
    }

    private void registerProgrammaticRoutes(List<ProgrammaticRoute> routes)
    {
        Map<String, Resource.Builder> resourcesByPath = new LinkedHashMap<>();
        for (ProgrammaticRoute route : routes) {
            Resource.Builder resourceBuilder = resourcesByPath.computeIfAbsent(route.path(), Resource::builder);
            ResourceMethod.Builder methodBuilder = resourceBuilder.addMethod(route.httpMethod());
            if (!route.consumes().isEmpty()) {
                methodBuilder.consumes(route.consumes());
            }
            if (!route.produces().isEmpty()) {
                methodBuilder.produces(route.produces());
            }
            if (route.managedAsync()) {
                methodBuilder.managedAsync();
            }
            methodBuilder.handledBy(route.resourceInstance(), route.method());
        }
        for (Resource.Builder resourceBuilder : resourcesByPath.values()) {
            registerResources(resourceBuilder.build());
        }
    }

    // Allows HK2 to retrieve instances of registered singleton resources that we got from Guice
    private static class SingletonsBinderBridge
            extends AbstractBinder
    {
        private final Map<Class<?>, Object> singletons;

        public SingletonsBinderBridge(Map<Class<?>, Object> singletons)
        {
            this.singletons = ImmutableMap.copyOf(singletons);
        }

        @Override
        public void configure()
        {
            for (Map.Entry<Class<?>, Object> singleton : singletons.entrySet()) {
                bind(singleton.getValue()).to(singleton.getKey());
            }
        }
    }

    private static final class CustomParameterValueParamProvider
            implements ValueParamProvider
    {
        private final List<CustomParameterProvider> delegates;
        private final Map<Parameter, CustomParameterExtractor> extractorCache = new MapMaker().weakKeys().makeMap();

        private CustomParameterValueParamProvider(List<CustomParameterProvider> delegates)
        {
            this.delegates = List.copyOf(requireNonNull(delegates, "delegates is null"));
        }

        @Override
        public Function<ContainerRequest, ?> getValueProvider(Parameter parameter)
        {
            CustomParameterProvider matched = null;
            for (CustomParameterProvider delegate : delegates) {
                if (delegate.supports(parameter.getRawType(), parameter.getType(), parameter.getAnnotations())) {
                    matched = delegate;
                    break;
                }
            }
            if (matched == null) {
                return null;
            }
            CustomParameterProvider provider = matched;
            return containerRequest -> {
                CustomParameterExtractor extractor = extractorCache.get(parameter);
                if (extractor == null) {
                    java.lang.reflect.Parameter reflectParameter = resolveReflectParameter(parameter, containerRequest);
                    extractor = provider.resolve(reflectParameter)
                            .orElseThrow(() -> new IllegalStateException("CustomParameterProvider returned empty for supported parameter: " + reflectParameter));
                    extractorCache.put(parameter, extractor);
                }
                try {
                    return extractor.extract(containerRequest);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
        }

        @Override
        public PriorityType getPriority()
        {
            return Priority.HIGH;
        }

        private static java.lang.reflect.Parameter resolveReflectParameter(Parameter jerseyParameter, ContainerRequest containerRequest)
        {
            Invocable invocable = containerRequest.getUriInfo().getMatchedResourceMethod().getInvocable();
            List<Parameter> invocableParameters = invocable.getParameters();
            int index = -1;
            for (int i = 0; i < invocableParameters.size(); i++) {
                if (invocableParameters.get(i) == jerseyParameter) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                throw new IllegalStateException("Could not find matching parameter in invocable: " + invocable);
            }
            java.lang.reflect.Parameter[] parameters = invocable.getDefinitionMethod().getParameters();
            if (index >= parameters.length) {
                throw new IllegalStateException("Not enough method parameters on " + invocable.getDefinitionMethod());
            }
            return parameters[index];
        }
    }

    @ManagedAsyncExecutor
    private static final class JerseyManagedAsyncExecutorProvider
            implements ExecutorServiceProvider
    {
        private final ManagedAsyncExecutorProvider delegate;

        private JerseyManagedAsyncExecutorProvider(ManagedAsyncExecutorProvider delegate)
        {
            this.delegate = requireNonNull(delegate, "delegate is null");
        }

        @Override
        public ExecutorService getExecutorService()
        {
            return delegate.getExecutorService();
        }

        @Override
        public void dispose(ExecutorService executorService) {}
    }
}
