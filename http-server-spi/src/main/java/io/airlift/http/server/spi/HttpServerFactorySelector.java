package io.airlift.http.server.spi;

import com.google.common.collect.ImmutableMap;
import jakarta.annotation.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

public final class HttpServerFactorySelector
{
    public static final String DEFAULT_IMPLEMENTATION = "jetty";

    private HttpServerFactorySelector() {}

    public static HttpServerFactory select(Optional<HttpServerFactory> explicitFactory, @Nullable String configuredImplementation)
    {
        if (explicitFactory.isPresent()) {
            HttpServerFactory factory = explicitFactory.orElseThrow();
            if (configuredImplementation != null && !configuredImplementation.isBlank()) {
                String configured = configuredImplementation.trim();
                if (!factory.getName().equalsIgnoreCase(configured)) {
                    throw new IllegalArgumentException(
                            "Explicit HttpServerFactory '%s' conflicts with configured http-server.implementation '%s'".formatted(
                                    factory.getName(),
                                    configured));
                }
            }
            return factory;
        }

        Map<String, HttpServerFactory> factories = loadFactories();
        if (factories.isEmpty()) {
            throw new IllegalStateException(
                    "No HttpServerFactory implementations found on classpath. Add io.airlift:http-server-jetty or io.airlift:http-server-netty.");
        }

        if (configuredImplementation != null && !configuredImplementation.isBlank()) {
            String key = configuredImplementation.trim().toLowerCase(Locale.ROOT);
            HttpServerFactory factory = factories.get(key);
            if (factory == null) {
                throw new IllegalArgumentException(
                        "Unknown http-server.implementation '%s'. Available implementations: %s".formatted(
                                configuredImplementation,
                                factories.keySet()));
            }
            return factory;
        }

        if (factories.size() == 1) {
            return factories.values().iterator().next();
        }

        HttpServerFactory defaultFactory = factories.get(DEFAULT_IMPLEMENTATION);
        if (defaultFactory != null) {
            return defaultFactory;
        }

        throw new IllegalStateException(
                "Multiple HttpServerFactory implementations found (%s) and default '%s' is not available. Configure http-server.implementation.".formatted(
                        factories.keySet(),
                        DEFAULT_IMPLEMENTATION));
    }

    private static Map<String, HttpServerFactory> loadFactories()
    {
        ImmutableMap.Builder<String, HttpServerFactory> builder = ImmutableMap.builder();
        for (HttpServerFactory factory : ServiceLoader.load(HttpServerFactory.class, HttpServerFactory.class.getClassLoader())) {
            builder.put(factory.getName().toLowerCase(Locale.ROOT), factory);
        }
        return builder.buildOrThrow();
    }
}
