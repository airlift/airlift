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
package io.airlift.http.server;

import com.google.common.annotations.VisibleForTesting;
import com.google.inject.Inject;
import io.airlift.node.NodeInfo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.channels.ServerSocketChannel;
import java.util.Locale;
import java.util.Optional;

public class HttpServerInfo
{
    private final URI httpUri;
    private final URI httpExternalUri;
    private final URI httpsUri;
    private final URI httpsExternalUri;

    private final ServerSocketChannel httpChannel;
    private final ServerSocketChannel httpsChannel;
    private final boolean httpChannelReusePort;
    private final boolean httpsChannelReusePort;

    @Inject
    public HttpServerInfo(HttpServerConfig config, Optional<HttpConfig> httpConfig, Optional<HttpsConfig> httpsConfig, NodeInfo nodeInfo)
    {
        if (config.isHttpEnabled()) {
            HttpConfig http = httpConfig.orElseThrow(() -> new IllegalArgumentException("httpConfig must be present when HTTP is enabled"));
            httpChannel = createChannel(nodeInfo.getBindIp(), http.getHttpPort(), http.getAcceptQueueSize());
            httpChannelReusePort = http.getHttpPort() == 0 && isReusePortEnabled(httpChannel);
            httpUri = buildUri("http", nodeInfo.getInternalAddress(), port(httpChannel));
            httpExternalUri = buildUri("http", nodeInfo.getExternalAddress(), httpUri.getPort());
        }
        else {
            httpChannel = null;
            httpChannelReusePort = false;
            httpUri = null;
            httpExternalUri = null;
        }

        if (config.isHttpsEnabled()) {
            HttpsConfig https = httpsConfig.orElseThrow(() -> new IllegalArgumentException("httpsConfig must be present when HTTPS is enabled"));
            httpsChannel = createChannel(nodeInfo.getBindIp(), https.getHttpsPort(), https.getAcceptQueueSize());
            httpsChannelReusePort = https.getHttpsPort() == 0 && isReusePortEnabled(httpsChannel);
            httpsUri = buildUri("https", nodeInfo.getInternalAddress(), port(httpsChannel));
            httpsExternalUri = buildUri("https", nodeInfo.getExternalAddress(), httpsUri.getPort());
        }
        else {
            httpsChannel = null;
            httpsChannelReusePort = false;
            httpsUri = null;
            httpsExternalUri = null;
        }
    }

    public URI getHttpUri()
    {
        return httpUri;
    }

    public URI getHttpExternalUri()
    {
        return httpExternalUri;
    }

    public URI getHttpsUri()
    {
        return httpsUri;
    }

    public URI getHttpsExternalUri()
    {
        return httpsExternalUri;
    }

    public ServerSocketChannel getHttpChannel()
    {
        return httpChannel;
    }

    public ServerSocketChannel getHttpsChannel()
    {
        return httpsChannel;
    }

    public boolean isHttpChannelReusePort()
    {
        return httpChannelReusePort;
    }

    public boolean isHttpsChannelReusePort()
    {
        return httpsChannelReusePort;
    }

    public void closeHttpChannel()
    {
        closeQuietly(httpChannel);
    }

    public void closeHttpsChannel()
    {
        closeQuietly(httpsChannel);
    }

    private static void closeQuietly(ServerSocketChannel channel)
    {
        if (channel != null && channel.isOpen()) {
            try {
                channel.close();
            }
            catch (IOException ignored) {
            }
        }
    }

    private static URI buildUri(String scheme, String host, int port)
    {
        try {
            return new URI(scheme, null, host, port, null, null, null);
        }
        catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @VisibleForTesting
    static int port(ServerSocketChannel channel)
    {
        try {
            return ((InetSocketAddress) channel.getLocalAddress()).getPort();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isReusePortEnabled(ServerSocketChannel channel)
    {
        try {
            return channel.supportedOptions().contains(StandardSocketOptions.SO_REUSEPORT)
                    && Boolean.TRUE.equals(channel.getOption(StandardSocketOptions.SO_REUSEPORT));
        }
        catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static boolean isLinux()
    {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private static ServerSocketChannel createChannel(InetAddress address, int port, int acceptQueueSize)
    {
        try {
            ServerSocketChannel channel = ServerSocketChannel.open();
            channel.socket().setReuseAddress(true);
            if (port == 0 && isLinux() && channel.supportedOptions().contains(StandardSocketOptions.SO_REUSEPORT)) {
                try {
                    channel.setOption(StandardSocketOptions.SO_REUSEPORT, true);
                }
                catch (IOException | UnsupportedOperationException ignored) {
                }
            }
            channel.socket().bind(new InetSocketAddress(address, port), acceptQueueSize);
            return channel;
        }
        catch (IOException e) {
            throw new UncheckedIOException("Failed to bind to %s:%s".formatted(address, port), e);
        }
    }
}
