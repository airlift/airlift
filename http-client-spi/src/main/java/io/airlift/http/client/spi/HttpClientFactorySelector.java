package io.airlift.http.client.spi;

import com.google.common.collect.ImmutableMap;
import jakarta.annotation.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

public final class HttpClientFactorySelector
{
    public static final String DEFAULT_IMPLEMENTATION = "jetty";

    private HttpClientFactorySelector() {}

    public static HttpClientFactory select(Optional<HttpClientFactory> explicitFactory, @Nullable String configuredImplementation)
    {
        if (explicitFactory.isPresent()) {
            HttpClientFactory factory = explicitFactory.orElseThrow();
            if (configuredImplementation != null && !configuredImplementation.isBlank()) {
                String configured = configuredImplementation.trim();
                if (!factory.getName().equalsIgnoreCase(configured)) {
                    throw new IllegalArgumentException(
                            "Explicit HttpClientFactory '%s' conflicts with configured http-client.implementation '%s'".formatted(
                                    factory.getName(),
                                    configured));
                }
            }
            return factory;
        }

        Map<String, HttpClientFactory> factories = loadFactories();
        if (factories.isEmpty()) {
            throw new IllegalStateException(
                    "No HttpClientFactory implementations found on classpath. Add io.airlift:http-client-jetty or io.airlift:http-client-netty.");
        }

        if (configuredImplementation != null && !configuredImplementation.isBlank()) {
            String key = configuredImplementation.trim().toLowerCase(Locale.ROOT);
            HttpClientFactory factory = factories.get(key);
            if (factory == null) {
                throw new IllegalArgumentException(
                        "Unknown http-client.implementation '%s'. Available implementations: %s".formatted(
                                configuredImplementation,
                                factories.keySet()));
            }
            return factory;
        }

        if (factories.size() == 1) {
            return factories.values().iterator().next();
        }

        HttpClientFactory defaultFactory = factories.get(DEFAULT_IMPLEMENTATION);
        if (defaultFactory != null) {
            return defaultFactory;
        }

        throw new IllegalStateException(
                "Multiple HttpClientFactory implementations found (%s) and default '%s' is not available. Configure http-client.implementation.".formatted(
                        factories.keySet(),
                        DEFAULT_IMPLEMENTATION));
    }

    private static Map<String, HttpClientFactory> loadFactories()
    {
        ImmutableMap.Builder<String, HttpClientFactory> builder = ImmutableMap.builder();
        for (HttpClientFactory factory : ServiceLoader.load(HttpClientFactory.class, HttpClientFactory.class.getClassLoader())) {
            builder.put(factory.getName().toLowerCase(Locale.ROOT), factory);
        }
        return builder.buildOrThrow();
    }
}
