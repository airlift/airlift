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
package io.airlift.configuration;

import com.google.common.collect.ComparisonChain;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Ordering;
import com.google.inject.Key;
import io.airlift.configuration.ConfigurationMetadata.AttributeMetadata;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedSet;

import static com.google.common.base.MoreObjects.toStringHelper;
import static io.airlift.configuration.ConfigurationMetadata.getConfigurationMetadata;
import static java.util.Objects.requireNonNull;

public class ConfigurationInspector
{
    public SortedSet<ConfigRecord<?>> inspect(ConfigurationFactory configurationFactory)
    {
        ImmutableSortedSet.Builder<ConfigRecord<?>> builder = ImmutableSortedSet.naturalOrder();
        for (ConfigurationProvider<?> configurationProvider : configurationFactory.getConfigurationProviders()) {
            ConfigRecord<?> result = new ConfigRecord<>(configurationFactory, configurationProvider);
            builder.add(result);
        }

        return builder.build();
    }

    private record InspectedValue(Object value, String formattedValue, boolean valid) {}

    private static InspectedValue inspectValue(Method getter, Object instance, String missingValue)
    {
        if (getter == null || instance == null) {
            return new InspectedValue(null, missingValue, false);
        }

        try {
            Object value = getter.invoke(instance);
            return new InspectedValue(value, formatValue(value), true);
        }
        catch (Throwable e) {
            return new InspectedValue(null, "-- ERROR --", false);
        }
    }

    private static String formatValue(Object value)
    {
        if (value == null) {
            return "----";
        }
        if (value instanceof Optional<?> optional) {
            return optional.map(Object::toString).orElse("----");
        }
        return value.toString();
    }

    private static boolean isSameValue(Object defaultValue, Object currentValue)
    {
        if (defaultValue instanceof Optional<?> optional) {
            defaultValue = optional.orElse(null);
        }
        if (currentValue instanceof Optional<?> optional) {
            currentValue = optional.orElse(null);
        }
        if (Objects.deepEquals(defaultValue, currentValue)) {
            return true;
        }
        if (defaultValue == null || currentValue == null) {
            return false;
        }
        if (!defaultValue.getClass().isArray()
                && defaultValue.getClass() == currentValue.getClass()
                && !overridesEquals(defaultValue.getClass())) {
            return Objects.equals(defaultValue.toString(), currentValue.toString());
        }
        return false;
    }

    private static boolean overridesEquals(Class<?> clazz)
    {
        try {
            return clazz.getMethod("equals", Object.class).getDeclaringClass() != Object.class;
        }
        catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static Optional<String> findConfiguredPropertyName(Map<String, String> properties, AttributeMetadata attribute, String prefix)
    {
        String propertyName = prefix + attribute.getInjectionPoint().getProperty();
        if (properties.containsKey(propertyName)) {
            return Optional.of(propertyName);
        }
        for (ConfigurationMetadata.InjectionPointMetaData legacy : attribute.getLegacyInjectionPoints()) {
            String legacyPropertyName = prefix + legacy.getProperty();
            if (properties.containsKey(legacyPropertyName)) {
                return Optional.of(legacyPropertyName);
            }
        }
        return Optional.empty();
    }

    public static class ConfigRecord<T>
            implements Comparable<ConfigRecord<?>>
    {
        private final Key<T> key;
        private final Class<T> configClass;
        private final String prefix;
        private final SortedSet<ConfigAttribute> attributes;

        private ConfigRecord(ConfigurationFactory configurationFactory, ConfigurationProvider<T> configurationProvider)
        {
            requireNonNull(configurationProvider, "configurationProvider");

            ConfigurationBinding<T> configurationBinding = configurationProvider.getConfigurationBinding();
            key = configurationBinding.key();
            configClass = configurationBinding.configClass();
            prefix = configurationBinding.prefix().orElse(null);

            ConfigurationMetadata<T> metadata = getConfigurationMetadata(configurationBinding.configClass());

            T defaults = configurationFactory.getDefaultConfig(configurationBinding.key());

            T instance = null;
            try {
                instance = configurationProvider.get();
            }
            catch (Throwable ignored) {
                // provider could blow up for any reason, which is fine for this code
                // this is catch throwable because we may get an AssertionError
            }

            String prefix = configurationBinding.prefix()
                    .map(value -> value + ".")
                    .orElse("");

            ImmutableSortedSet.Builder<ConfigAttribute> builder = ImmutableSortedSet.naturalOrder();
            for (AttributeMetadata attribute : metadata.getAttributes().values()) {
                String propertyName = prefix + attribute.getInjectionPoint().getProperty();
                Method getter = attribute.getGetter();

                InspectedValue defaultValue = inspectValue(getter, defaults, "-- none --");
                InspectedValue currentValue = inspectValue(getter, instance, "-- n/a --");
                boolean isDefault = defaultValue.valid()
                        && currentValue.valid()
                        && isSameValue(defaultValue.value(), currentValue.value());
                Optional<String> configuredPropertyName = findConfiguredPropertyName(configurationFactory.getProperties(), attribute, prefix);
                String description = attribute.getDescription();
                if (description == null) {
                    description = "";
                }

                if (attribute.isHidden() && !Boolean.getBoolean("config.includeHidden")) {
                    continue;
                }

                builder.add(new ConfigAttribute(
                        attribute.getName(),
                        propertyName,
                        defaultValue.formattedValue(),
                        currentValue.formattedValue(),
                        description,
                        attribute.isSecuritySensitive(),
                        isDefault,
                        configuredPropertyName));
            }
            attributes = builder.build();
        }

        public Key<T> getKey()
        {
            return key;
        }

        public Class<T> getConfigClass()
        {
            return configClass;
        }

        public String getPrefix()
        {
            return prefix;
        }

        public SortedSet<ConfigAttribute> getAttributes()
        {
            return attributes;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            ConfigRecord<?> that = (ConfigRecord<?>) o;

            return key.equals(that.key);
        }

        @Override
        public int hashCode()
        {
            return key.hashCode();
        }

        @Override
        public int compareTo(ConfigRecord<?> that)
        {
            return ComparisonChain.start()
                    .compare(String.valueOf(this.key.getTypeLiteral().getType()), String.valueOf(that.key.getTypeLiteral().getType()))
                    .compare(String.valueOf(this.key.getAnnotationType()), String.valueOf(that.key.getAnnotationType()))
                    .compare(this.key, that.key, Ordering.arbitrary())
                    .result();
        }
    }

    public static class ConfigAttribute
            implements Comparable<ConfigAttribute>
    {
        private final String attributeName;
        private final String propertyName;
        private final String defaultValue;
        private final String currentValue;
        private final String description;
        private final boolean isDefault;
        private final Optional<String> configuredPropertyName;

        // todo this class needs to be updated to include the concept of deprecated property names

        private ConfigAttribute(
                String attributeName,
                String propertyName,
                String defaultValue,
                String currentValue,
                String description,
                boolean securitySensitive,
                boolean isDefault,
                Optional<String> configuredPropertyName)
        {
            requireNonNull(attributeName, "attributeName");
            requireNonNull(propertyName, "propertyName");
            requireNonNull(defaultValue, "defaultValue");
            requireNonNull(currentValue, "currentValue");
            requireNonNull(description, "description");
            requireNonNull(configuredPropertyName, "configuredPropertyName");

            this.attributeName = attributeName;
            this.propertyName = propertyName;
            if (securitySensitive) {
                this.defaultValue = "[REDACTED]";
            }
            else {
                this.defaultValue = defaultValue;
            }
            if (securitySensitive) {
                this.currentValue = "[REDACTED]";
            }
            else {
                this.currentValue = currentValue;
            }
            this.description = description;
            this.isDefault = isDefault;
            this.configuredPropertyName = configuredPropertyName;
        }

        public String getAttributeName()
        {
            return attributeName;
        }

        public String getPropertyName()
        {
            return propertyName;
        }

        public String getDefaultValue()
        {
            return defaultValue;
        }

        public String getCurrentValue()
        {
            return currentValue;
        }

        public String getDescription()
        {
            return description;
        }

        public boolean isDefault()
        {
            return isDefault;
        }

        public Optional<String> getConfiguredPropertyName()
        {
            return configuredPropertyName;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }

            ConfigAttribute that = (ConfigAttribute) o;

            return attributeName.equals(that.attributeName);
        }

        @Override
        public int hashCode()
        {
            return attributeName.hashCode();
        }

        @Override
        public int compareTo(ConfigAttribute that)
        {
            return this.attributeName.compareTo(that.attributeName);
        }

        @Override
        public String toString()
        {
            return toStringHelper(this)
                    .add("attributeName", attributeName)
                    .add("propertyName", propertyName)
                    .add("defaultValue", defaultValue)
                    .add("currentValue", currentValue)
                    .add("description", description)
                    .toString();
        }
    }
}
