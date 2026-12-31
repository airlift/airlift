package io.airlift.bootstrap;

import io.airlift.configuration.Config;
import io.airlift.configuration.ConfigHidden;

public class BootstrapConfig
{
    private Boolean quiet;
    private Boolean logDefaultConfiguration;

    public Boolean isQuiet()
    {
        return quiet;
    }

    @Config("bootstrap.quiet")
    @ConfigHidden
    public BootstrapConfig setQuiet(Boolean quiet)
    {
        this.quiet = quiet;
        return this;
    }

    public Boolean isLogDefaultConfiguration()
    {
        return logDefaultConfiguration;
    }

    @Config("bootstrap.log-default-configuration")
    @ConfigHidden
    public BootstrapConfig setLogDefaultConfiguration(Boolean logDefaultConfiguration)
    {
        this.logDefaultConfiguration = logDefaultConfiguration;
        return this;
    }
}
