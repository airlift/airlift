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
package io.airlift.bootstrap;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableList.Builder;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedMap;
import com.google.inject.Binder;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.Stage;
import com.google.inject.spi.Message;
import io.airlift.configuration.ConfigPropertyMetadata;
import io.airlift.configuration.ConfigurationFactory;
import io.airlift.configuration.ConfigurationInspector;
import io.airlift.configuration.ConfigurationInspector.ConfigAttribute;
import io.airlift.configuration.ConfigurationInspector.ConfigRecord;
import io.airlift.configuration.ConfigurationModule;
import io.airlift.configuration.WarningsMonitor;
import io.airlift.configuration.secrets.SecretsPluginManager;
import io.airlift.configuration.secrets.SecretsResolver;
import io.airlift.configuration.secrets.env.EnvironmentVariableSecretProvider;
import io.airlift.log.Logger;
import io.airlift.log.Logging;
import io.airlift.log.LoggingConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.ErrorManager;
import java.util.logging.Handler;

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static io.airlift.bootstrap.ClosingBinder.closingBinder;
import static io.airlift.bootstrap.FuzzyMatcher.findSimilar;
import static io.airlift.configuration.ConfigurationLoader.getSystemProperties;
import static io.airlift.configuration.ConfigurationLoader.loadPropertiesFrom;
import static io.airlift.configuration.TomlConfiguration.createTomlConfiguration;
import static java.lang.Boolean.parseBoolean;
import static java.util.Objects.requireNonNull;

/**
 * Entry point for an application built using the platform codebase.
 * <p>
 * This class will:
 * <ul>
 * <li>load, validate and bind configurations</li>
 * <li>initialize logging</li>
 * <li>set up bootstrap management</li>
 * <li>create an Guice injector</li>
 * </ul>
 */
public class Bootstrap
{
    private static final CopyOnWriteArrayList<BootstrapListener> listeners = new CopyOnWriteArrayList<>();

    private final String name;
    private final Logger log;

    private enum State
    {
        UNINITIALIZED, CONFIGURED, INITIALIZED
    }

    private final List<Module> modules;

    private Map<String, String> requiredConfigurationProperties;
    private Map<String, String> optionalConfigurationProperties;
    private boolean initializeLogging = true;
    private boolean envInterpolation = true;
    private boolean useSystemProperties = true;
    private boolean quiet = parseBoolean(System.getProperty("airlift.quiet"));
    private boolean logDefaultConfiguration = parseBooleanProperty("airlift.log-default-configuration", true);
    private boolean loadSecretsPlugins;
    private boolean skipErrorReporting;

    private State state = State.UNINITIALIZED;
    private ConfigurationFactory configurationFactory;
    private SecretsResolver secretsResolver;

    public Bootstrap(String name, Module... modules)
    {
        this(name, ImmutableList.copyOf(modules));
    }

    public Bootstrap(Iterable<? extends Module> modules)
    {
        this("Bootstrap", modules);
    }

    public Bootstrap(Module... modules)
    {
        this(ImmutableList.copyOf(modules));
    }

    public Bootstrap(String name, Iterable<? extends Module> modules)
    {
        this.name = requireNonNull(name, "name is null");
        this.modules = ImmutableList.copyOf(modules);
        this.log = Logger.get(name);
    }

    /**
     * Adds a class-loader-wide listener for bootstrap attempts that begin after registration.
     */
    public static void addListener(BootstrapListener listener)
    {
        listeners.add(requireNonNull(listener, "listener is null"));
    }

    /**
     * Removes a class-loader-wide listener from bootstrap attempts that begin after removal.
     * An attempt already in progress continues using its initial listener snapshot.
     */
    public static void removeListener(BootstrapListener listener)
    {
        listeners.remove(requireNonNull(listener, "listener is null"));
    }

    public Bootstrap setRequiredConfigurationProperty(String key, String value)
    {
        if (this.requiredConfigurationProperties == null) {
            this.requiredConfigurationProperties = new TreeMap<>();
        }
        this.requiredConfigurationProperties.put(key, value);
        return this;
    }

    public Bootstrap setRequiredConfigurationProperties(Map<String, String> requiredConfigurationProperties)
    {
        if (this.requiredConfigurationProperties == null) {
            this.requiredConfigurationProperties = new TreeMap<>();
        }
        this.requiredConfigurationProperties.putAll(requiredConfigurationProperties);
        return this;
    }

    public Bootstrap setOptionalConfigurationProperty(String key, String value)
    {
        if (this.optionalConfigurationProperties == null) {
            this.optionalConfigurationProperties = new TreeMap<>();
        }
        this.optionalConfigurationProperties.put(key, value);
        return this;
    }

    public Bootstrap setOptionalConfigurationProperties(Map<String, String> optionalConfigurationProperties)
    {
        if (this.optionalConfigurationProperties == null) {
            this.optionalConfigurationProperties = new TreeMap<>();
        }
        this.optionalConfigurationProperties.putAll(optionalConfigurationProperties);
        return this;
    }

    public Bootstrap doNotInitializeLogging()
    {
        return withInitializeLogging(false);
    }

    public Bootstrap disableEnvInterpolation()
    {
        return withEnvInterpolation(false);
    }

    public Bootstrap disableSystemProperties()
    {
        return withUseSystemProperties(false);
    }

    public Bootstrap quiet()
    {
        return withQuiet(true);
    }

    public Bootstrap doNotLogDefaultConfiguration()
    {
        return withLogDefaultConfiguration(false);
    }

    public Bootstrap loadSecretsPlugins()
    {
        return withLoadSecretsPlugins(true);
    }

    public Bootstrap skipErrorReporting()
    {
        return withSkipErrorReporting(true);
    }

    public Bootstrap withInitializeLogging(boolean initializeLogging)
    {
        this.initializeLogging = initializeLogging;
        return this;
    }

    public Bootstrap withQuiet(boolean quiet)
    {
        this.quiet = quiet;
        return this;
    }

    public Bootstrap withLogDefaultConfiguration(boolean logDefaultConfiguration)
    {
        this.logDefaultConfiguration = logDefaultConfiguration;
        return this;
    }

    public Bootstrap withLoadSecretsPlugins(boolean load)
    {
        this.loadSecretsPlugins = load;
        return this;
    }

    public Bootstrap withSkipErrorReporting(boolean skip)
    {
        this.skipErrorReporting = skip;
        return this;
    }

    public Bootstrap withEnvInterpolation(boolean interpolate)
    {
        this.envInterpolation = interpolate;
        return this;
    }

    public Bootstrap withUseSystemProperties(boolean useSystemProperties)
    {
        this.useSystemProperties = useSystemProperties;
        return this;
    }

    /**
     * Validate configuration and return used properties.
     */
    public Set<ConfigPropertyMetadata> configure()
    {
        checkState(state == State.UNINITIALIZED, "Already configured");
        state = State.CONFIGURED;

        Logging logging = null;
        if (initializeLogging) {
            logging = Logging.initialize();
        }

        this.secretsResolver = envInterpolation ?
                new SecretsResolver(ImmutableMap.of("env", new EnvironmentVariableSecretProvider())) :
                new SecretsResolver(ImmutableMap.of());

        if (loadSecretsPlugins) {
            log.info("Loading secrets plugins");
            String secretsConfigFile = System.getProperty("secretsConfig");
            if (secretsConfigFile != null) {
                SecretsPluginManager secretsPluginManager = new SecretsPluginManager(createTomlConfiguration(new File(secretsConfigFile)));
                secretsPluginManager.installPlugins();
                secretsPluginManager.load();
                this.secretsResolver = secretsPluginManager.getSecretsResolver();
            }
        }

        Map<String, String> requiredProperties;
        if (requiredConfigurationProperties == null) {
            // initialize configuration
            log.info("Loading configuration");

            requiredProperties = Map.of();
            String configFile = System.getProperty("config");
            if (configFile != null) {
                try {
                    requiredProperties = loadPropertiesFrom(configFile);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        else {
            requiredProperties = requiredConfigurationProperties;
        }
        Map<String, String> unusedProperties = new TreeMap<>(requiredProperties);

        // combine property sources
        Map<String, String> properties = new HashMap<>();
        if (optionalConfigurationProperties != null) {
            properties.putAll(optionalConfigurationProperties);
        }
        properties.putAll(requiredProperties);

        if (useSystemProperties) {
            properties.putAll(getSystemProperties());
        }

        // replace secrets in property values
        List<Message> errors = new ArrayList<>();
        properties = ImmutableSortedMap.copyOf(secretsResolver.getResolvedConfiguration(properties, (key, error) -> {
            unusedProperties.remove(key);
            errors.add(new Message(error.getMessage()));
        }));

        List<Message> warnings = new ArrayList<>();
        configurationFactory = new ConfigurationFactory(properties, warning -> warnings.add(new Message(warning)));

        BootstrapConfig bootstrapConfig = configurationFactory.build(BootstrapConfig.class);
        Boolean quietConfig = bootstrapConfig.isQuiet();
        Boolean logDefaultConfigurationConfig = bootstrapConfig.isLogDefaultConfiguration();

        // initialize logging
        if (logging != null) {
            LoggingConfiguration configuration = configurationFactory.build(LoggingConfiguration.class);
            logging.configure(configuration);
            Logging configuredLogging = logging;
            List<LoggingBootstrap> loggingBootstraps = modules.stream()
                    .filter(LoggingBootstrap.class::isInstance)
                    .map(LoggingBootstrap.class::cast)
                    .toList();
            if (!loggingBootstraps.isEmpty()) {
                LoggingBootstrapContext loggingBootstrapContext = new LoggingBootstrapContext()
                {
                    @Override
                    public ConfigurationFactory getConfigurationFactory()
                    {
                        return configurationFactory;
                    }

                    @Override
                    public Map<String, String> getLogAnnotations()
                    {
                        return configuredLogging.getLogAnnotations();
                    }

                    @Override
                    public ErrorManager createErrorManager()
                    {
                        return configuredLogging.createErrorManager();
                    }

                    @Override
                    public void addRootHandler(Handler handler)
                    {
                        java.util.logging.Logger.getLogger("").addHandler(handler);
                    }
                };
                try {
                    for (LoggingBootstrap loggingBootstrap : loggingBootstraps) {
                        loggingBootstrap.initializeLogging(loggingBootstrapContext);
                    }
                }
                catch (Exception e) {
                    throw new RuntimeException("Failed to initialize logging bootstrap", e);
                }
            }
        }

        // Register configuration classes defined in the modules
        errors.addAll(configurationFactory.registerConfigurationClasses(modules));

        // Validate configuration classes
        errors.addAll(configurationFactory.validateRegisteredConfigurationProvider());

        // at this point all config file properties should be used
        // so we can calculate the unused properties
        Set<String> usedProperties = configurationFactory.getUsedProperties().stream()
                .map(ConfigPropertyMetadata::name)
                .collect(toImmutableSet());
        unusedProperties.keySet().removeAll(usedProperties);

        for (String key : unusedProperties.keySet()) {
            errors.add(new Message(("Configuration property '%s' was not used" + suggest(key, configurationFactory.getAllSeenProperties())).formatted(key)));
        }

        // If there are configuration errors, fail-fast to keep output clean
        if (!skipErrorReporting && !errors.isEmpty()) {
            throw new ApplicationConfigurationException(errors, warnings);
        }

        boolean isQuiet = (quietConfig == null) ? quiet : quietConfig;
        boolean shouldLogConfiguration = !isQuiet && log.isInfoEnabled();
        SortedSet<ConfigRecord<?>> configRecords = (shouldLogConfiguration || !skipErrorReporting)
                ? new ConfigurationInspector().inspect(configurationFactory)
                : null;

        // Log effective configuration
        if (shouldLogConfiguration) {
            boolean shouldLogDefaultConfiguration = (logDefaultConfigurationConfig == null) ? logDefaultConfiguration : logDefaultConfigurationConfig;
            logConfiguration(configRecords, shouldLogDefaultConfiguration);
        }

        if (!skipErrorReporting) {
            addDefaultConfigurationWarnings(configRecords, warnings);
        }

        // Log any warnings
        if (!skipErrorReporting && !warnings.isEmpty()) {
            StringBuilder message = new StringBuilder();
            message.append("Configuration warnings\n");
            message.append("==========\n\n");
            message.append("Configuration should be updated:\n\n");
            for (int index = 0; index < warnings.size(); index++) {
                message.append("%s) %s\n".formatted(index + 1, warnings.get(index)));
            }
            message.append("\n");
            message.append("==========");
            log.warn(message.toString());
        }

        return configurationFactory.getUsedProperties();
    }

    public Injector initialize()
    {
        List<BootstrapListener> listeners = List.copyOf(Bootstrap.listeners);
        LifeCycleModule lifeCycleModule = new LifeCycleModule(name);
        try {
            checkState(state != State.INITIALIZED, "Already initialized");
            if (state == State.UNINITIALIZED) {
                configure();
            }
            state = State.INITIALIZED;

            // system modules
            Builder<Module> moduleList = ImmutableList.builder();
            moduleList.add(lifeCycleModule);
            moduleList.add(new ConfigurationModule(configurationFactory));
            moduleList.add(binder -> closingBinder(binder).registerCloseable(configurationFactory));
            moduleList.add(binder -> binder.bind(WarningsMonitor.class).toInstance(log::warn));

            // disable broken Guice "features"
            moduleList.add(Binder::disableCircularProxies);
            moduleList.add(Binder::requireExplicitBindings);
            moduleList.add(Binder::requireExactBindingAnnotations);

            moduleList.add(binder -> binder.bind(SecretsResolver.class).toInstance(secretsResolver));
            moduleList.addAll(modules);

            // create the injector
            Injector injector = Guice.createInjector(Stage.PRODUCTION, moduleList.build());

            injector.getInstance(LifeCycleManager.class).start();
            notifyInitialized(listeners, injector);
            return injector;
        }
        catch (RuntimeException failure) {
            try {
                lifeCycleModule.stopAfterInitializationFailure();
            }
            catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            notifyFailed(listeners, failure);
            throw failure;
        }
    }

    private void notifyInitialized(List<BootstrapListener> listeners, Injector injector)
    {
        for (BootstrapListener listener : listeners) {
            try {
                listener.bootstrapInitialized(this, injector);
            }
            catch (RuntimeException listenerFailure) {
                log.warn(listenerFailure, "Bootstrap listener failed after initialization");
            }
        }
    }

    private void notifyFailed(List<BootstrapListener> listeners, Throwable failure)
    {
        for (BootstrapListener listener : listeners) {
            try {
                listener.bootstrapFailed(this, failure);
            }
            catch (RuntimeException listenerFailure) {
                if (failure != listenerFailure) {
                    failure.addSuppressed(listenerFailure);
                }
            }
        }
    }

    private void logConfiguration(SortedSet<ConfigRecord<?>> configRecords, boolean logDefaultConfiguration)
    {
        ColumnPrinter columnPrinter = makePrinterForConfiguration(configRecords, logDefaultConfiguration);
        for (String line : columnPrinter.generateOutput()) {
            log.info(line);
        }
    }

    private static ColumnPrinter makePrinterForConfiguration(SortedSet<ConfigRecord<?>> configRecords, boolean logDefaultConfiguration)
    {
        ColumnPrinter columnPrinter = new ColumnPrinter("PROPERTY", "DEFAULT", "RUNTIME", "DESCRIPTION");

        for (ConfigRecord<?> record : configRecords) {
            for (ConfigAttribute attribute : record.getAttributes()) {
                if (!logDefaultConfiguration && attribute.isDefault()) {
                    continue;
                }
                columnPrinter.addValues(
                        attribute.getPropertyName(),
                        attribute.getDefaultValue(),
                        attribute.getCurrentValue(),
                        attribute.getDescription());
            }
        }
        return columnPrinter;
    }

    private static void addDefaultConfigurationWarnings(SortedSet<ConfigRecord<?>> configRecords, List<Message> warnings)
    {
        Map<String, String> defaultConfiguredProperties = new TreeMap<>();
        Set<String> nonDefaultConfiguredProperties = new HashSet<>();

        for (ConfigRecord<?> record : configRecords) {
            for (ConfigAttribute attribute : record.getAttributes()) {
                attribute.getConfiguredPropertyName().ifPresent(propertyName -> {
                    if (attribute.isDefault()) {
                        defaultConfiguredProperties.putIfAbsent(propertyName, attribute.getDefaultValue());
                    }
                    else {
                        nonDefaultConfiguredProperties.add(propertyName);
                    }
                });
            }
        }

        defaultConfiguredProperties.keySet().removeAll(nonDefaultConfiguredProperties);
        defaultConfiguredProperties.forEach((propertyName, defaultValue) ->
                warnings.add(new Message("Configuration property '%s' is explicitly set to its default value '%s'".formatted(propertyName, defaultValue))));
    }

    private static boolean parseBooleanProperty(String name, boolean defaultValue)
    {
        String value = System.getProperty(name);
        return (value == null) ? defaultValue : parseBoolean(value);
    }

    private static String suggest(String key, Set<String> knownProperties)
    {
        List<String> suggestions = findSimilar(key, knownProperties, 3);
        if (suggestions.isEmpty()) {
            return "";
        }

        return ". Did you mean to use " + switch (suggestions.size()) {
            case 3 -> "'" + suggestions.get(0) + "', '" + suggestions.get(1) + "' or '" + suggestions.get(2) + "'?";
            case 2 -> "'" + suggestions.get(0) + "' or '" + suggestions.get(1) + "'?";
            default -> "'" + suggestions.get(0) + "'?";
        };
    }
}
