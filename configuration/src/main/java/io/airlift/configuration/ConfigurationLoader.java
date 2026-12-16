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

import com.google.common.collect.ImmutableSortedMap;
import io.airlift.log.Logger;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.Maps.fromProperties;
import static java.util.Objects.requireNonNull;

public final class ConfigurationLoader
{
    private static final Logger log = Logger.get(ConfigurationLoader.class);
    private static final CopyOnWriteArrayList<ConfigurationLoadListener> listeners = new CopyOnWriteArrayList<>();

    private ConfigurationLoader() {}

    /**
     * Adds a class-loader-wide listener for the property files read after registration.
     */
    public static void addListener(ConfigurationLoadListener listener)
    {
        listeners.add(requireNonNull(listener, "listener is null"));
    }

    public static void removeListener(ConfigurationLoadListener listener)
    {
        listeners.remove(requireNonNull(listener, "listener is null"));
    }

    public static Map<String, String> loadProperties()
            throws IOException
    {
        Map<String, String> result = new TreeMap<>();
        String configFile = System.getProperty("config");
        if (configFile != null) {
            result.putAll(loadPropertiesFrom(configFile));
        }

        result.putAll(getSystemProperties());

        return ImmutableSortedMap.copyOf(result);
    }

    /**
     * Loads properties from the given file
     *
     * @param path file path
     * @return properties
     * @throws IOException errors
     */
    public static Map<String, String> loadPropertiesFrom(String path)
            throws IOException
    {
        requireNonNull(path, "path is null");
        Map<String, String> result;
        try {
            result = readPropertiesFrom(path);
        }
        catch (IOException | IllegalArgumentException failure) {
            notifyLoadFailed(path, failure);
            throw failure;
        }
        notifyLoaded(path, listener -> listener.propertiesLoaded(path, result));
        return result;
    }

    static void notifyLoaded(String path, Consumer<ConfigurationLoadListener> notification)
    {
        for (ConfigurationLoadListener listener : listeners) {
            try {
                notification.accept(listener);
            }
            catch (RuntimeException listenerFailure) {
                log.warn(listenerFailure, "Configuration load listener failed for %s", path);
            }
        }
    }

    static void notifyLoadFailed(String path, Exception failure)
    {
        for (ConfigurationLoadListener listener : listeners) {
            try {
                listener.propertiesLoadFailed(path, failure);
            }
            catch (RuntimeException listenerFailure) {
                if (failure != listenerFailure) {
                    failure.addSuppressed(listenerFailure);
                }
            }
        }
    }

    private static Map<String, String> readPropertiesFrom(String path)
            throws IOException
    {
        Properties properties = new Properties();
        try (InputStream inputStream = new FileInputStream(path)) {
            properties.load(inputStream);
        }

        return fromProperties(properties).entrySet().stream()
                .collect(toImmutableMap(Entry::getKey, entry -> entry.getValue().trim()));
    }

    public static Map<String, String> getSystemProperties()
    {
        Properties systemProperties = System.getProperties();
        synchronized (systemProperties) {
            return fromProperties(systemProperties);
        }
    }
}
