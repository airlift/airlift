package io.airlift.jaxrs.netty.routing;

import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public final class SimpleFeatureContext
        implements FeatureContext
{
    public record RegisteredComponent(Object instance, Integer priorityOverride, Map<Class<?>, Integer> contracts)
    {
        public RegisteredComponent(Object instance, Integer priorityOverride)
        {
            this(instance, priorityOverride, null);
        }

        public boolean matchesContract(Class<?> contract)
        {
            return contracts == null || contracts.containsKey(contract);
        }

        public int priorityFor(Class<?> contract, int fallbackPriority)
        {
            if (contracts != null) {
                Integer contractPriority = contracts.get(contract);
                if (contractPriority != null && contractPriority >= 0) {
                    return contractPriority;
                }
            }
            return priorityOverride != null ? priorityOverride : fallbackPriority;
        }
    }

    private final List<RegisteredComponent> registeredComponents = new ArrayList<>();
    private final Set<Class<?>> registeredClasses;
    private final Map<String, Object> properties;
    private final Map<Class<?>, Object> instancesByClass = new LinkedHashMap<>();
    private final Map<Class<?>, Map<Class<?>, Integer>> contractsByClass = new LinkedHashMap<>();
    private final Configuration configuration;

    public SimpleFeatureContext()
    {
        this(new LinkedHashMap<>(), new LinkedHashSet<>());
    }

    SimpleFeatureContext(Map<String, Object> properties, Set<Class<?>> registeredClasses)
    {
        this.properties = requireNonNull(properties, "properties is null");
        this.registeredClasses = requireNonNull(registeredClasses, "registeredClasses is null");
        this.configuration = new LiveConfiguration();
    }

    public List<RegisteredComponent> getRegisteredComponents()
    {
        return List.copyOf(registeredComponents);
    }

    @Override
    public Configuration getConfiguration()
    {
        return configuration;
    }

    @Override
    public FeatureContext property(String name, Object value)
    {
        requireNonNull(name, "name is null");
        if (value == null) {
            properties.remove(name);
        }
        else {
            properties.put(name, value);
        }
        return this;
    }

    @Override
    public FeatureContext register(Class<?> componentClass)
    {
        requireNonNull(componentClass, "componentClass is null");
        if (registeredClasses.contains(componentClass)) {
            return this;
        }
        return registerInternal(instantiate(componentClass), null, null);
    }

    @Override
    public FeatureContext register(Class<?> componentClass, int priority)
    {
        requireNonNull(componentClass, "componentClass is null");
        if (registeredClasses.contains(componentClass)) {
            return this;
        }
        return registerInternal(instantiate(componentClass), priority, null);
    }

    @Override
    public FeatureContext register(Class<?> componentClass, Class<?>... contracts)
    {
        requireNonNull(componentClass, "componentClass is null");
        if (registeredClasses.contains(componentClass)) {
            return this;
        }
        return registerInternal(instantiate(componentClass), null, toContractMap(contracts));
    }

    @Override
    public FeatureContext register(Class<?> componentClass, Map<Class<?>, Integer> contracts)
    {
        requireNonNull(componentClass, "componentClass is null");
        if (registeredClasses.contains(componentClass)) {
            return this;
        }
        return registerInternal(instantiate(componentClass), null, copyContractMap(contracts));
    }

    @Override
    public FeatureContext register(Object component)
    {
        requireNonNull(component, "component is null");
        return registerInternal(component, null, null);
    }

    @Override
    public FeatureContext register(Object component, int priority)
    {
        requireNonNull(component, "component is null");
        return registerInternal(component, priority, null);
    }

    @Override
    public FeatureContext register(Object component, Class<?>... contracts)
    {
        requireNonNull(component, "component is null");
        return registerInternal(component, null, toContractMap(contracts));
    }

    @Override
    public FeatureContext register(Object component, Map<Class<?>, Integer> contracts)
    {
        requireNonNull(component, "component is null");
        return registerInternal(component, null, copyContractMap(contracts));
    }

    private FeatureContext registerInternal(Object component, Integer priorityOverride, Map<Class<?>, Integer> contracts)
    {
        Class<?> componentClass = component.getClass();
        if (!registeredClasses.add(componentClass)) {
            return this;
        }
        instancesByClass.put(componentClass, component);
        if (contracts != null) {
            contractsByClass.put(componentClass, contracts);
        }
        registeredComponents.add(new RegisteredComponent(component, priorityOverride, contracts));
        return this;
    }

    private static Map<Class<?>, Integer> toContractMap(Class<?>... contracts)
    {
        if (contracts == null || contracts.length == 0) {
            return null;
        }
        Map<Class<?>, Integer> map = new LinkedHashMap<>(contracts.length);
        for (Class<?> contract : contracts) {
            if (contract != null) {
                map.put(contract, -1);
            }
        }
        return map.isEmpty() ? null : Collections.unmodifiableMap(map);
    }

    private static Map<Class<?>, Integer> copyContractMap(Map<Class<?>, Integer> contracts)
    {
        if (contracts == null || contracts.isEmpty()) {
            return null;
        }
        Map<Class<?>, Integer> copy = new LinkedHashMap<>(contracts.size());
        for (Map.Entry<Class<?>, Integer> entry : contracts.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), entry.getValue() == null ? -1 : entry.getValue());
            }
        }
        return copy.isEmpty() ? null : Collections.unmodifiableMap(copy);
    }

    private static Object instantiate(Class<?> componentClass)
    {
        try {
            var ctor = componentClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Cannot instantiate JAX-RS component: " + componentClass.getName(), e);
        }
    }

    private final class LiveConfiguration
            implements Configuration
    {
        @Override
        public RuntimeType getRuntimeType()
        {
            return RuntimeType.SERVER;
        }

        @Override
        public Map<String, Object> getProperties()
        {
            return Collections.unmodifiableMap(properties);
        }

        @Override
        public Object getProperty(String name)
        {
            return properties.get(name);
        }

        @Override
        public Collection<String> getPropertyNames()
        {
            return Collections.unmodifiableCollection(new ArrayList<>(properties.keySet()));
        }

        @Override
        public boolean isEnabled(Feature feature)
        {
            return feature != null && registeredClasses.contains(feature.getClass());
        }

        @Override
        public boolean isEnabled(Class<? extends Feature> featureClass)
        {
            return featureClass != null && registeredClasses.contains(featureClass);
        }

        @Override
        public boolean isRegistered(Object component)
        {
            return component != null && instancesByClass.containsKey(component.getClass());
        }

        @Override
        public boolean isRegistered(Class<?> componentClass)
        {
            return componentClass != null && registeredClasses.contains(componentClass);
        }

        @Override
        public Map<Class<?>, Integer> getContracts(Class<?> componentClass)
        {
            Map<Class<?>, Integer> contracts = contractsByClass.get(componentClass);
            return contracts == null ? Map.of() : contracts;
        }

        @Override
        public Set<Class<?>> getClasses()
        {
            return Collections.unmodifiableSet(registeredClasses);
        }

        @Override
        public Set<Object> getInstances()
        {
            return Collections.unmodifiableSet(new LinkedHashSet<>(instancesByClass.values()));
        }
    }
}
