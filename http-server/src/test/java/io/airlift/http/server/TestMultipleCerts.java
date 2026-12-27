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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.Closer;
import com.google.common.net.HostAndPort;
import com.google.inject.Provider;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeConfig;
import io.airlift.node.NodeInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.weakref.jmx.testing.TestingMBeanServer;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;

import static com.google.common.io.Resources.getResource;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestMultipleCerts
{
    static {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
    }

    @Parameter
    private String serverImplementation;

    @Test
    public void test()
            throws Exception
    {
        HttpHandler handler = (request, response) -> {
            response.setStatus(200);
            response.getOutputStream().write((request.getServerName() + " OK").getBytes(UTF_8));
        };

        HttpServerConfig config = new HttpServerConfig()
                .setImplementation(serverImplementation)
                .setLogEnabled(false)
                .setHttpEnabled(false)
                .setHttpsEnabled(true);
        HttpsConfig httpsConfig = new HttpsConfig()
                .setHttpsPort(0)
                .setKeystorePath(getResource("multiple-certs/server.p12").getPath())
                .setKeystorePassword("airlift");

        NodeInfo nodeInfo = new NodeInfo(new NodeConfig()
                .setEnvironment("test")
                .setNodeInternalAddress("localhost"));

        HttpServerInfo httpServerInfo = new HttpServerInfo(config, Optional.empty(), Optional.of(httpsConfig), nodeInfo);

        Provider<HttpServer> serverProvider = () -> {
            try {
                HttpServer server = new HttpServer(
                        "multiple-certs",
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
                server.start();
                return server;
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        try (Closer closer = Closer.create()) {
            HttpServer server = serverProvider.get();
            closer.register(() -> {
                try {
                    server.stop();
                }
                catch (Exception ignore) {
                }
            });
            server.start();

            NettyHttpClient client = new NettyHttpClient(new HttpClientConfig()
                    .setTrustStorePath(getResource("multiple-certs/server.p12").getPath())
                    .setTrustStorePassword("airlift"));
            closer.register(client);

            int httpsPort = httpServerInfo.getHttpsUri().getPort();

            tryHost(client, HostAndPort.fromParts("localhost", httpsPort));

            for (String name : List.of("127.0.0.1", "::1")) {
                assertThatThrownBy(() -> tryHost(client, HostAndPort.fromParts(name, httpsPort)))
                        .hasMessageStartingWith(name + " Failed communicating with server")
                        .hasRootCauseMessage("No subject alternative names present");
            }

            // test is skipped unless name is manually added to /etc/hosts:
            //
            // 127.0.0.1 single1 single2 single3 single4
            //
            for (String name : List.of("single1", "single2", "single3", "single4")) {
                if (doesDomainResolveToLocalhost(name)) {
                    tryHost(client, HostAndPort.fromParts(name, httpsPort));
                }
            }
        }
    }

    private static boolean doesDomainResolveToLocalhost(String name)
    {
        try {
            InetAddress localhost = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            return ImmutableList.copyOf(InetAddress.getAllByName(name)).contains(localhost);
        }
        catch (UnknownHostException ignored) {
            return false;
        }
    }

    private static void tryHost(NettyHttpClient client, HostAndPort address)
    {
        try {
            StatusResponse statusResponse = client.execute(
                    prepareGet()
                            .setUri(URI.create("https://" + address))
                            .build(),
                    createStatusResponseHandler());
            assertThat(statusResponse.getStatusCode()).isEqualTo(200);
        }
        catch (Exception e) {
            throw new RuntimeException(address.getHost() + " " + e.getMessage(), e);
        }
    }
}
