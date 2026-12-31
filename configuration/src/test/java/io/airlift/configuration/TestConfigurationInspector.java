package io.airlift.configuration;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.airlift.configuration.ConfigurationInspector.ConfigAttribute;
import io.airlift.configuration.ConfigurationInspector.ConfigRecord;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static io.airlift.configuration.ConfigBinder.configBinder;
import static java.util.function.Function.identity;
import static org.assertj.core.api.Assertions.assertThat;

public class TestConfigurationInspector
{
    @Test
    public void testDefaultValue()
    {
        List<String> defaultString = getConfigRecord().getAttributes()
                .stream()
                .map(ConfigAttribute::getDefaultValue)
                .collect(toImmutableList());
        assertThat(defaultString).isEqualTo(ImmutableList.of("----"));
    }

    @Test
    public void testCurrentValue()
    {
        List<String> currentString = getConfigRecord().getAttributes()
                .stream()
                .map(ConfigAttribute::getCurrentValue)
                .collect(toImmutableList());
        assertThat(currentString).isEqualTo(ImmutableList.of("string"));
    }

    @Test
    public void testIsDefault()
    {
        Map<String, String> properties = ImmutableMap.<String, String>builder()
                .put("changed-string", "custom")
                .put("explicit-default-string", "default")
                .put("dashed-string", "----")
                .put("changed-secret", "super-secret")
                .put("changed-pattern", "foo.*")
                .build();
        ConfigurationFactory configurationFactory = new ConfigurationFactory(properties);
        configurationFactory.registerConfigurationClasses(binder -> {
            configBinder(binder).bindConfig(ConfigForDefaultComparison.class);
            configBinder(binder).bindConfigDefaults(ConfigForDefaultComparison.class, config -> {
                config.setBoundDefaultUnchanged("bound");
                config.setBoundDefaultChanged("bound");
            });
        });

        Map<String, ConfigAttribute> attributes = new ConfigurationInspector()
                .inspect(configurationFactory).stream()
                .collect(onlyElement())
                .getAttributes().stream()
                .collect(toImmutableMap(ConfigAttribute::getPropertyName, identity()));

        assertThat(attributes.get("unchanged-string").isDefault()).isTrue();
        assertThat(attributes.get("unchanged-string").getConfiguredPropertyName()).isEmpty();
        assertThat(attributes.get("changed-string").isDefault()).isFalse();
        assertThat(attributes.get("changed-string").getConfiguredPropertyName()).contains("changed-string");
        assertThat(attributes.get("explicit-default-string").isDefault()).isTrue();
        assertThat(attributes.get("explicit-default-string").getConfiguredPropertyName()).contains("explicit-default-string");
        assertThat(attributes.get("dashed-string").isDefault()).isFalse();
        assertThat(attributes.get("dashed-string").getConfiguredPropertyName()).contains("dashed-string");

        assertThat(attributes.get("unchanged-secret").isDefault()).isTrue();
        assertThat(attributes.get("unchanged-secret").getConfiguredPropertyName()).isEmpty();
        assertThat(attributes.get("unchanged-secret").getDefaultValue()).isEqualTo("[REDACTED]");
        assertThat(attributes.get("unchanged-secret").getCurrentValue()).isEqualTo("[REDACTED]");

        assertThat(attributes.get("changed-secret").isDefault()).isFalse();
        assertThat(attributes.get("changed-secret").getConfiguredPropertyName()).contains("changed-secret");
        assertThat(attributes.get("changed-secret").getDefaultValue()).isEqualTo("[REDACTED]");
        assertThat(attributes.get("changed-secret").getCurrentValue()).isEqualTo("[REDACTED]");

        assertThat(attributes.get("unchanged-pattern").isDefault()).isTrue();
        assertThat(attributes.get("changed-pattern").isDefault()).isFalse();

        assertThat(attributes.get("bound-default-unchanged").isDefault()).isTrue();
        assertThat(attributes.get("bound-default-changed").isDefault()).isTrue();

        ConfigurationFactory legacyFactory = new ConfigurationFactory(ImmutableMap.of("legacy-string", "default"));
        legacyFactory.registerConfigurationClasses(binder -> configBinder(binder).bindConfig(ConfigForDefaultComparison.class));
        Map<String, ConfigAttribute> legacyAttributes = new ConfigurationInspector()
                .inspect(legacyFactory).stream()
                .collect(onlyElement())
                .getAttributes().stream()
                .collect(toImmutableMap(ConfigAttribute::getPropertyName, identity()));
        assertThat(legacyAttributes.get("unchanged-string").isDefault()).isTrue();
        assertThat(legacyAttributes.get("unchanged-string").getConfiguredPropertyName()).contains("legacy-string");

        ConfigurationFactory overriddenBoundFactory = new ConfigurationFactory(ImmutableMap.of("bound-default-changed", "override"));
        overriddenBoundFactory.registerConfigurationClasses(binder -> {
            configBinder(binder).bindConfig(ConfigForDefaultComparison.class);
            configBinder(binder).bindConfigDefaults(ConfigForDefaultComparison.class, config -> {
                config.setBoundDefaultUnchanged("bound");
                config.setBoundDefaultChanged("bound");
            });
        });
        Map<String, ConfigAttribute> overriddenAttributes = new ConfigurationInspector()
                .inspect(overriddenBoundFactory).stream()
                .collect(onlyElement())
                .getAttributes().stream()
                .collect(toImmutableMap(ConfigAttribute::getPropertyName, identity()));
        assertThat(overriddenAttributes.get("bound-default-unchanged").isDefault()).isTrue();
        assertThat(overriddenAttributes.get("bound-default-changed").isDefault()).isFalse();
    }

    private ConfigRecord<?> getConfigRecord()
    {
        Map<String, String> properties = ImmutableMap.of("stringValue", "string");
        ConfigurationFactory configurationFactory = new ConfigurationFactory(properties);
        configurationFactory.registerConfigurationClasses(binder -> configBinder(binder).bindConfig(ConfigWithOptionalValue.class));
        return new ConfigurationInspector()
                .inspect(configurationFactory).stream()
                .collect(onlyElement());
    }

    public static class ConfigWithOptionalValue
    {
        private String stringValue;
        private boolean booleanValue;

        @Config("stringValue")
        public ConfigWithOptionalValue setStringValue(String stringValue)
        {
            this.stringValue = stringValue;
            return this;
        }

        public Optional<String> getStringValue()
        {
            return Optional.ofNullable(stringValue);
        }

        @Config("booleanValue")
        @ConfigHidden
        public ConfigWithOptionalValue setHiddenValue(boolean booleanValue)
        {
            this.booleanValue = booleanValue;
            return this;
        }

        public Optional<Boolean> getHiddenValue()
        {
            return Optional.of(booleanValue);
        }
    }

    public static class ConfigForDefaultComparison
    {
        private String unchangedString = "default";
        private String changedString = "default";
        private String explicitDefaultString = "default";
        private String dashedString;
        private String unchangedSecret;
        private String changedSecret;
        private Pattern unchangedPattern = Pattern.compile(".*");
        private Pattern changedPattern = Pattern.compile(".*");
        private String boundDefaultUnchanged = "initial";
        private String boundDefaultChanged = "initial";

        public String getUnchangedString()
        {
            return unchangedString;
        }

        @Config("unchanged-string")
        @LegacyConfig("legacy-string")
        public ConfigForDefaultComparison setUnchangedString(String unchangedString)
        {
            this.unchangedString = unchangedString;
            return this;
        }

        public String getChangedString()
        {
            return changedString;
        }

        @Config("changed-string")
        public ConfigForDefaultComparison setChangedString(String changedString)
        {
            this.changedString = changedString;
            return this;
        }

        public String getExplicitDefaultString()
        {
            return explicitDefaultString;
        }

        @Config("explicit-default-string")
        public ConfigForDefaultComparison setExplicitDefaultString(String explicitDefaultString)
        {
            this.explicitDefaultString = explicitDefaultString;
            return this;
        }

        public String getDashedString()
        {
            return dashedString;
        }

        @Config("dashed-string")
        public ConfigForDefaultComparison setDashedString(String dashedString)
        {
            this.dashedString = dashedString;
            return this;
        }

        public String getUnchangedSecret()
        {
            return unchangedSecret;
        }

        @ConfigSecuritySensitive
        @Config("unchanged-secret")
        public ConfigForDefaultComparison setUnchangedSecret(String unchangedSecret)
        {
            this.unchangedSecret = unchangedSecret;
            return this;
        }

        public String getChangedSecret()
        {
            return changedSecret;
        }

        @ConfigSecuritySensitive
        @Config("changed-secret")
        public ConfigForDefaultComparison setChangedSecret(String changedSecret)
        {
            this.changedSecret = changedSecret;
            return this;
        }

        public Pattern getUnchangedPattern()
        {
            return unchangedPattern;
        }

        @Config("unchanged-pattern")
        public ConfigForDefaultComparison setUnchangedPattern(String unchangedPattern)
        {
            this.unchangedPattern = Pattern.compile(unchangedPattern);
            return this;
        }

        public Pattern getChangedPattern()
        {
            return changedPattern;
        }

        @Config("changed-pattern")
        public ConfigForDefaultComparison setChangedPattern(String changedPattern)
        {
            this.changedPattern = Pattern.compile(changedPattern);
            return this;
        }

        public String getBoundDefaultUnchanged()
        {
            return boundDefaultUnchanged;
        }

        @Config("bound-default-unchanged")
        public ConfigForDefaultComparison setBoundDefaultUnchanged(String boundDefaultUnchanged)
        {
            this.boundDefaultUnchanged = boundDefaultUnchanged;
            return this;
        }

        public String getBoundDefaultChanged()
        {
            return boundDefaultChanged;
        }

        @Config("bound-default-changed")
        public ConfigForDefaultComparison setBoundDefaultChanged(String boundDefaultChanged)
        {
            this.boundDefaultChanged = boundDefaultChanged;
            return this;
        }
    }
}
