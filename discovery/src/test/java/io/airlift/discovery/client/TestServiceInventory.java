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
package io.airlift.discovery.client;

import com.google.common.collect.Iterables;
import com.google.common.io.Resources;
import com.google.common.net.MediaType;
import com.sun.net.httpserver.HttpServer;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.json.JsonCodec;
import io.airlift.node.NodeInfo;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestServiceInventory
{
    @Test
    public void testNullServiceInventory()
    {
        try (NettyHttpClient httpClient = new NettyHttpClient()) {
            ServiceInventory serviceInventory = new ServiceInventory(
                    new ServiceInventoryConfig(),
                    new NodeInfo("test"),
                    JsonCodec.jsonCodec(ServiceDescriptorsRepresentation.class),
                    httpClient);

            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(0);
            serviceInventory.updateServiceInventory();
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(0);
        }
    }

    @Test
    public void testFileServiceInventory()
            throws Exception
    {
        try (NettyHttpClient httpClient = new NettyHttpClient()) {
            ServiceInventoryConfig serviceInventoryConfig = new ServiceInventoryConfig()
                    .setServiceInventoryUri(Resources.getResource("service-inventory.json").toURI());

            ServiceInventory serviceInventory = new ServiceInventory(
                    serviceInventoryConfig,
                    new NodeInfo("test"),
                    JsonCodec.jsonCodec(ServiceDescriptorsRepresentation.class),
                    httpClient);

            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery"))).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery", "general"))).isEqualTo(2);
            serviceInventory.updateServiceInventory();
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery"))).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery", "general"))).isEqualTo(2);
        }
    }

    @Test
    public void testHttpServiceInventory()
            throws Exception
    {
        byte[] serviceInventoryBytes = Resources.toString(Resources.getResource("service-inventory.json"), UTF_8).getBytes(UTF_8);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.JSON_UTF_8.toString());
            exchange.sendResponseHeaders(200, serviceInventoryBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(serviceInventoryBytes);
            }
        });
        server.start();
        try (NettyHttpClient httpClient = new NettyHttpClient()) {
            URI serverUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            ServiceInventoryConfig serviceInventoryConfig = new ServiceInventoryConfig()
                    .setServiceInventoryUri(serverUri);

            ServiceInventory serviceInventory = new ServiceInventory(
                    serviceInventoryConfig,
                    new NodeInfo("test"),
                    JsonCodec.jsonCodec(ServiceDescriptorsRepresentation.class),
                    httpClient);

            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery"))).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery", "general"))).isEqualTo(2);
            serviceInventory.updateServiceInventory();
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors())).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery"))).isEqualTo(2);
            assertThat(Iterables.size(serviceInventory.getServiceDescriptors("discovery", "general"))).isEqualTo(2);
        }
        finally {
            server.stop(0);
        }
    }
}
