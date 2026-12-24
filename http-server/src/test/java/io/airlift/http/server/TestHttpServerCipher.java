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
package io.airlift.http.server;

import com.google.common.collect.ImmutableSet;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.weakref.jmx.testing.TestingMBeanServer;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;

import static com.google.common.io.MoreFiles.deleteRecursively;
import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static com.google.common.io.Resources.getResource;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static java.nio.file.Files.createTempDirectory;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD;

@TestInstance(PER_CLASS)
@Execution(SAME_THREAD)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestHttpServerCipher
{
    static {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
    }

    @Parameter
    private String serverImplementation;

    private static final String KEY_STORE_PATH = constructKeyStorePath();
    private static final String KEY_STORE_PASSWORD = "airlift";
    public static final String CIPHER_1 = "TLS_DHE_RSA_WITH_AES_128_CBC_SHA256";
    public static final String CIPHER_2 = "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256";
    public static final String CIPHER_3 = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";

    private File tempDir;

    private static String constructKeyStorePath()
    {
        try {
            return new File(getResource("test.keystore").toURI()).getAbsolutePath();
        }
        catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    @BeforeEach
    public void setup()
            throws IOException
    {
        tempDir = createTempDirectory(null).toFile();
    }

    @AfterEach
    public void teardown()
            throws Exception
    {
        deleteRecursively(tempDir.toPath(), ALLOW_INSECURE);
    }

    @Test
    public void testIncludeCipherEmpty()
            throws Exception
    {
        HttpServerConfig config = createHttpServerConfig();
        HttpsConfig httpsConfig = createHttpsConfig()
                .setHttpsExcludedCipherSuites("")
                .setHttpsIncludedCipherSuites(" ,   ");
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.empty(), Optional.of(httpsConfig), nodeInfo);
        HttpServer server = createServer(nodeInfo, httpServerInfo, config, httpsConfig);
        try {
            server.start();
            URI httpsUri = httpServerInfo.getHttpsUri();

            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_1)) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_2)) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_3)) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testIncludedCipher()
            throws Exception
    {
        HttpServerConfig config = createHttpServerConfig();
        HttpsConfig httpsConfig = createHttpsConfig()
                .setHttpsExcludedCipherSuites("")
                .setHttpsIncludedCipherSuites(CIPHER_1 + "," + CIPHER_2);
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.empty(), Optional.of(httpsConfig), nodeInfo);
        HttpServer server = createServer(nodeInfo, httpServerInfo, config, httpsConfig);
        try {
            server.start();
            URI httpsUri = httpServerInfo.getHttpsUri();

            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_1)) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_2)) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_3)) {
                assertThatThrownBy(() -> httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()))
                        .isInstanceOf(UncheckedIOException.class);
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    public void testExcludedCipher()
            throws Exception
    {
        HttpServerConfig config = createHttpServerConfig();
        HttpsConfig httpsConfig = createHttpsConfig()
                .setHttpsExcludedCipherSuites(CIPHER_1 + "," + CIPHER_2);
        NodeInfo nodeInfo = new NodeInfo("test");
        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.empty(), Optional.of(httpsConfig), nodeInfo);
        HttpServer server = createServer(nodeInfo, httpServerInfo, config, httpsConfig);

        try {
            server.start();
            URI httpsUri = httpServerInfo.getHttpsUri();

            try (NettyHttpClient httpClient = createClientIncludeCiphers()) {
                assertThat(httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
            }
            try (NettyHttpClient httpClient = createClientIncludeCiphers(CIPHER_1, CIPHER_2)) {
                assertThatThrownBy(() -> httpClient.execute(prepareGet().setUri(httpsUri).build(), createStatusResponseHandler()))
                        .isInstanceOf(UncheckedIOException.class);
            }
        }
        finally {
            server.stop();
        }
    }

    private HttpServerConfig createHttpServerConfig()
    {
        return new HttpServerConfig()
                .setImplementation(serverImplementation)
                .setHttpEnabled(false)
                .setHttpsEnabled(true)
                .setLogPath(new File(tempDir, "http-request.log").getAbsolutePath());
    }

    private static HttpsConfig createHttpsConfig()
    {
        return new HttpsConfig()
                .setHttpsPort(0)
                .setKeystorePath(KEY_STORE_PATH)
                .setKeystorePassword(KEY_STORE_PASSWORD);
    }

    private static NettyHttpClient createClientIncludeCiphers(String... includedCipherSuites)
    {
        HttpClientConfig clientConfig = new HttpClientConfig()
                .setHttp2Enabled(false)
                .setVerifyHostname(false)
                .setTrustStorePath(KEY_STORE_PATH)
                .setTrustStorePassword(KEY_STORE_PASSWORD)
                .setHttpsExcludedCipherSuites("");
        if (includedCipherSuites.length > 0) {
            clientConfig.setHttpsIncludedCipherSuites(String.join(",", includedCipherSuites));
        }
        return new NettyHttpClient(clientConfig);
    }

    private static HttpServer createServer(NodeInfo nodeInfo, HttpServerInfo httpServerInfo, HttpServerConfig config, HttpsConfig httpsConfig)
    {
        return createServer(new DummyHandler(), nodeInfo, httpServerInfo, config, httpsConfig);
    }

    private static HttpServer createServer(HttpHandler handler, NodeInfo nodeInfo, HttpServerInfo httpServerInfo, HttpServerConfig config, HttpsConfig httpsConfig)
    {
        try {
            HttpServer httpServer = new HttpServer(
                    "test",
                    httpServerInfo,
                    nodeInfo,
                    config,
                    Optional.empty(),
                    Optional.of(httpsConfig),
                    handler,
                    ImmutableSet.of(new DummyFilter()),
                    ImmutableSet.of(),
                    ServerFeature.defaults(),
                    ClientCertificate.NONE,
                    Optional.of(new TestingMBeanServer()));
            httpServer.start();
            return httpServer;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
