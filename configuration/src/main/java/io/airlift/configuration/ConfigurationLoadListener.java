/*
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

import java.io.IOException;
import java.util.Map;

/**
 * Observes the configuration files read through {@link ConfigurationLoader#loadPropertiesFrom}
 * and {@link TomlConfiguration#createTomlConfiguration}. Listeners are registered for the class
 * loader, so a listener sees only the files read through this copy of the classes.
 * <p>
 * The configuration is passed as it appears in the file, before secrets are resolved, so it
 * includes any value written in the file literally. A listener that throws a runtime exception
 * does not affect the caller, and the exception is logged, so it should not include a value.
 */
public interface ConfigurationLoadListener
{
    default void propertiesLoaded(String path, Map<String, String> properties) {}

    /**
     * A TOML file, such as the configuration of the secrets plugins.
     */
    default void tomlLoaded(String path, TomlConfiguration configuration) {}

    /**
     * @param failure what the caller receives: an {@link IOException} or, for a malformed
     *         properties file, an {@link IllegalArgumentException}; for a TOML file that cannot
     *         be read or parsed, the TOML parser's exception
     */
    default void propertiesLoadFailed(String path, Exception failure) {}
}
