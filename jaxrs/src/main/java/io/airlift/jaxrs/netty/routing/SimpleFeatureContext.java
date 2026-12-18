package io.airlift.jaxrs.netty.routing;

import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.FeatureContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

public final class SimpleFeatureContext
        implements FeatureContext
{
    public record RegisteredComponent(Object instance, Integer priorityOverride) {}

    private final List<RegisteredComponent> registeredComponents = new ArrayList<>();

    public List<RegisteredComponent> getRegisteredComponents()
    {
        return List.copyOf(registeredComponents);
    }

    @Override
    public Configuration getConfiguration()
    {
        throw new UnsupportedOperationException("FeatureContext.getConfiguration is not supported");
    }

    @Override
    public FeatureContext property(String name, Object value)
    {
        return this;
    }

    @Override
    public FeatureContext register(Class<?> componentClass)
    {
        return register(instantiate(componentClass));
    }

    @Override
    public FeatureContext register(Class<?> componentClass, int priority)
    {
        return register(instantiate(componentClass), priority);
    }

    @Override
    public FeatureContext register(Class<?> componentClass, Class<?>... contracts)
    {
        return register(instantiate(componentClass));
    }

    @Override
    public FeatureContext register(Class<?> componentClass, Map<Class<?>, Integer> contracts)
    {
        return register(instantiate(componentClass), contracts);
    }

    @Override
    public FeatureContext register(Object component)
    {
        registeredComponents.add(new RegisteredComponent(requireNonNull(component, "component is null"), null));
        return this;
    }

    @Override
    public FeatureContext register(Object component, int priority)
    {
        registeredComponents.add(new RegisteredComponent(requireNonNull(component, "component is null"), priority));
        return this;
    }

    @Override
    public FeatureContext register(Object component, Class<?>... contracts)
    {
        return register(component);
    }

    @Override
    public FeatureContext register(Object component, Map<Class<?>, Integer> contracts)
    {
        requireNonNull(component, "component is null");
        Integer priority = (contracts == null || contracts.isEmpty()) ? null : contracts.values().iterator().next();
        registeredComponents.add(new RegisteredComponent(component, priority));
        return this;
    }

    private static Object instantiate(Class<?> componentClass)
    {
        requireNonNull(componentClass, "componentClass is null");
        try {
            var ctor = componentClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Cannot instantiate JAX-RS component: " + componentClass.getName(), e);
        }
    }
}
