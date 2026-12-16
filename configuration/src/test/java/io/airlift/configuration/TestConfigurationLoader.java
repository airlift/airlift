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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.google.common.io.MoreFiles.deleteRecursively;
import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static io.airlift.configuration.ConfigurationLoader.loadProperties;
import static io.airlift.configuration.ConfigurationLoader.loadPropertiesFrom;
import static java.nio.file.Files.createTempDirectory;
import static java.nio.file.Files.createTempFile;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
public class TestConfigurationLoader
{
    private File tempDir;

    @BeforeAll
    public void setup()
            throws IOException
    {
        tempDir = createTempDirectory(null).toFile();
    }

    @AfterAll
    public void teardown()
            throws IOException
    {
        deleteRecursively(tempDir.toPath(), ALLOW_INSECURE);
    }

    @Test
    public void testLoadsFromSystemProperties()
            throws IOException
    {
        System.setProperty("test", "foo");

        Map<String, String> properties = loadProperties();

        assertThat(properties.get("test")).isEqualTo("foo");

        System.clearProperty("test");
    }

    @Test
    public void testLoadsFromFile()
            throws IOException
    {
        File file = createConfigFile(out -> out.print("test: foo"));
        System.setProperty("config", file.getAbsolutePath());

        Map<String, String> properties = loadProperties();

        assertThat(properties.get("test")).isEqualTo("foo");
        assertThat(properties.get("config")).isEqualTo(file.getAbsolutePath());

        System.clearProperty("config");
    }

    @Test
    public void testTrimWhitespaceFromFile()
            throws IOException
    {
        File file = createConfigFile(out -> {
            out.println(" \t trim-whitespace-key1 \t =  \t key1-value \t ");
            out.println(" \t trim-whitespace-key2 \t =  \t key2-value \t ");
        });
        System.setProperty("config", file.getAbsolutePath());
        System.setProperty("trim-whitespace-key2", " \t key2-value \t ");

        Map<String, String> properties = loadProperties();

        // config files are often human-managed and we need to be permissive, stripping trailing whitespace if any
        assertThat(properties.get("trim-whitespace-key1")).isEqualTo("key1-value");

        // trailing whitespace in JVM property value is not so likely to be unintentional, so preserve it
        assertThat(properties.get("trim-whitespace-key2")).isEqualTo(" \t key2-value \t ");

        System.clearProperty("trim-whitespace-key2");
        System.clearProperty("config");
    }

    @Test
    public void testSystemOverridesFile()
            throws IOException
    {
        File file = createConfigFile(out -> {
            out.println("key1: original");
            out.println("key2: original");
        });
        System.setProperty("config", file.getAbsolutePath());
        System.setProperty("key1", "overridden");

        Map<String, String> properties = loadProperties();

        assertThat(properties.get("config")).isEqualTo(file.getAbsolutePath());
        assertThat(properties.get("key1")).isEqualTo("overridden");
        assertThat(properties.get("key2")).isEqualTo("original");

        System.clearProperty("key1");
        System.clearProperty("config");
    }

    @Test
    public void testListenerObservesLoadedFiles()
            throws IOException
    {
        File file = createConfigFile(out -> {
            out.println("key1: value1");
            out.println("key2: ${ENV:SECRET}");
        });
        File missing = new File(tempDir, "missing.properties");

        List<String> loaded = new ArrayList<>();
        List<Map<String, String>> loadedProperties = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        ConfigurationLoadListener listener = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoaded(String path, Map<String, String> properties)
            {
                loaded.add(path);
                loadedProperties.add(properties);
            }

            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                failed.add(path);
            }
        };

        ConfigurationLoader.addListener(listener);
        try {
            Map<String, String> properties = loadPropertiesFrom(file.getAbsolutePath());
            assertThatThrownBy(() -> loadPropertiesFrom(missing.getAbsolutePath()))
                    .isInstanceOf(IOException.class);

            assertThat(loaded).containsExactly(file.getAbsolutePath());
            // as in the file: secrets are not resolved
            assertThat(loadedProperties).containsExactly(properties);
            assertThat(properties).containsEntry("key2", "${ENV:SECRET}");
            assertThat(failed).containsExactly(missing.getAbsolutePath());
        }
        finally {
            ConfigurationLoader.removeListener(listener);
        }

        loadPropertiesFrom(file.getAbsolutePath());
        assertThat(loaded).hasSize(1);
    }

    @Test
    public void testListenerIsToldAboutMalformedFile()
            throws IOException
    {
        // Properties.load rejects a malformed Unicode escape with IllegalArgumentException
        File file = createConfigFile(out -> out.println("key: \\uZZZZ"));

        List<Exception> failures = new ArrayList<>();
        ConfigurationLoadListener listener = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                failures.add(failure);
            }
        };

        ConfigurationLoader.addListener(listener);
        try {
            assertThatThrownBy(() -> loadPropertiesFrom(file.getAbsolutePath()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(failures).singleElement().isInstanceOf(IllegalArgumentException.class);
        }
        finally {
            ConfigurationLoader.removeListener(listener);
        }
    }

    @Test
    public void testListenerRethrowingTheFailureDoesNotReplaceIt()
            throws IOException
    {
        File file = createConfigFile(out -> out.println("key: \\uZZZZ"));

        List<Exception> seen = new ArrayList<>();
        ConfigurationLoadListener rethrowing = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                seen.add(failure);
                throw (IllegalArgumentException) failure;
            }
        };
        ConfigurationLoadListener recording = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                seen.add(failure);
            }
        };

        ConfigurationLoader.addListener(rethrowing);
        ConfigurationLoader.addListener(recording);
        try {
            Throwable thrown = catchThrowable(() -> loadPropertiesFrom(file.getAbsolutePath()));

            assertThat(thrown).isInstanceOf(IllegalArgumentException.class).hasNoSuppressedExceptions();
            // both listeners were told, about the caller's own exception
            assertThat(seen).containsExactly((Exception) thrown, (Exception) thrown);
        }
        finally {
            ConfigurationLoader.removeListener(rethrowing);
            ConfigurationLoader.removeListener(recording);
        }
    }

    @Test
    public void testNullPathIsRejectedWithoutNotifyingListeners()
    {
        List<Exception> failures = new ArrayList<>();
        ConfigurationLoadListener listener = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                failures.add(failure);
            }
        };

        ConfigurationLoader.addListener(listener);
        try {
            assertThatThrownBy(() -> loadPropertiesFrom(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("path is null");
            assertThat(failures).isEmpty();
        }
        finally {
            ConfigurationLoader.removeListener(listener);
        }
    }

    @Test
    public void testListenerFailuresAreIsolated()
            throws IOException
    {
        File file = createConfigFile(out -> out.println("key1: value1"));
        File missing = new File(tempDir, "missing.properties");

        IllegalStateException listenerFailure = new IllegalStateException("listener failure");
        ConfigurationLoadListener listener = new ConfigurationLoadListener()
        {
            @Override
            public void propertiesLoaded(String path, Map<String, String> properties)
            {
                throw listenerFailure;
            }

            @Override
            public void propertiesLoadFailed(String path, Exception failure)
            {
                throw listenerFailure;
            }
        };

        ConfigurationLoader.addListener(listener);
        try {
            assertThat(loadPropertiesFrom(file.getAbsolutePath())).containsEntry("key1", "value1");
            assertThatThrownBy(() -> loadPropertiesFrom(missing.getAbsolutePath()))
                    .isInstanceOf(IOException.class)
                    .hasSuppressedException(listenerFailure);
        }
        finally {
            ConfigurationLoader.removeListener(listener);
        }
    }

    private File createConfigFile(Consumer<PrintStream> contentProvider)
            throws IOException
    {
        File file = createTempFile(tempDir.toPath(), "config", ".properties").toFile();
        try (PrintStream out = new PrintStream(new FileOutputStream(file))) {
            contentProvider.accept(out);
        }
        return file;
    }
}
