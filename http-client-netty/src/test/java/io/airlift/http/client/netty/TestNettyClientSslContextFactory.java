package io.airlift.http.client.netty;

import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.security.ssl.OpenSslEd25519KeyManager;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;

import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.KeyStore;
import java.util.Optional;

import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.security.mtls.AutomaticMtls.addCertificateAndKeyForCurrentNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestNettyClientSslContextFactory
{
    private static final String SHARED_SECRET = "shared-secret-value-with-enough-entropy-0123456789";
    private static final String WRONG_SECRET = "wrong-secret-value-with-enough-entropy-01234567890";
    private static final String ENVIRONMENT = "test";

    @Test
    void testAutomaticHttpsUsesOpenSslWhenAvailable()
    {
        HttpClientConfig config = new HttpClientConfig()
                .setAutomaticHttpsSharedSecret(SHARED_SECRET);

        SslContext context = NettyClientSslContextFactory.createSslContext(config, Optional.of(ENVIRONMENT), true);
        if (OpenSsl.isAvailable()) {
            assertThat(context).isInstanceOf(OpenSslContext.class);
        }
    }

    @Test
    void testAutomaticHttpsHandshakeValidationWithOpenSsl()
            throws Exception
    {
        verifyAutomaticHttpsHandshake(KeyManagerFactory.getDefaultAlgorithm());
    }

    @Test
    void testAutomaticHttpsHandshakeValidationWithPkixKeyManagerAndOpenSsl()
            throws Exception
    {
        verifyAutomaticHttpsHandshake("PKIX");
    }

    private static void verifyAutomaticHttpsHandshake(String keyManagerAlgorithm)
            throws Exception
    {
        KeyStore serverKeyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        serverKeyStore.load(null, null);
        addCertificateAndKeyForCurrentNode(SHARED_SECRET, ENVIRONMENT, serverKeyStore, "secret");

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(keyManagerAlgorithm);
        kmf.init(serverKeyStore, "secret".toCharArray());

        SslContextBuilder serverSslBuilder = OpenSsl.isAvailable()
                ? SslContextBuilder.forServer(OpenSslEd25519KeyManager.wrap(kmf))
                : SslContextBuilder.forServer(kmf);
        SslContext serverSsl = serverSslBuilder
                .sslProvider(OpenSsl.isAvailable() ? SslProvider.OPENSSL : SslProvider.JDK)
                .build();

        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel serverChannel = null;
        try {
            serverChannel = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>()
                    {
                        @Override
                        protected void initChannel(SocketChannel ch)
                        {
                            ch.pipeline().addLast(
                                    serverSsl.newHandler(ch.alloc()),
                                    new HttpServerCodec(),
                                    new HttpObjectAggregator(65536),
                                    new SimpleChannelInboundHandler<FullHttpRequest>()
                                    {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest msg)
                                        {
                                            DefaultFullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                                            resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
                                            ctx.writeAndFlush(resp);
                                        }
                                    });
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();

            int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();

            // Matching shared secret and matching IP SAN succeeds
            HttpClientConfig validConfig = new HttpClientConfig()
                    .setAutomaticHttpsSharedSecret(SHARED_SECRET);
            try (NettyHttpClient client = new NettyHttpClient("test-valid", validConfig, java.util.List.of(), Optional.of(ENVIRONMENT), Optional.empty())) {
                StatusResponse response = client.execute(
                        prepareGet().setUri(URI.create("https://127-0-0-1.ip:" + port + "/")).build(),
                        createStatusResponseHandler());
                assertThat(response.getStatusCode()).isEqualTo(200);
            }

            // Wrong shared secret is rejected
            HttpClientConfig wrongSecretConfig = new HttpClientConfig()
                    .setAutomaticHttpsSharedSecret(WRONG_SECRET);
            try (NettyHttpClient client = new NettyHttpClient("test-wrong-secret", wrongSecretConfig, java.util.List.of(), Optional.of(ENVIRONMENT), Optional.empty())) {
                assertThatThrownBy(() -> client.execute(
                        prepareGet().setUri(URI.create("https://127-0-0-1.ip:" + port + "/")).build(),
                        createStatusResponseHandler()))
                        .isInstanceOf(UncheckedIOException.class);
            }

            // Mismatched hostname ("localhost" is not in AutomaticMtls SANs) is rejected when verifyHostname=true
            HttpClientConfig verifyHostConfig = new HttpClientConfig()
                    .setAutomaticHttpsSharedSecret(SHARED_SECRET)
                    .setVerifyHostname(true);
            try (NettyHttpClient client = new NettyHttpClient("test-wrong-host", verifyHostConfig, java.util.List.of(), Optional.of(ENVIRONMENT), Optional.empty())) {
                assertThatThrownBy(() -> client.execute(
                        prepareGet().setUri(URI.create("https://localhost:" + port + "/")).build(),
                        createStatusResponseHandler()))
                        .isInstanceOf(UncheckedIOException.class);
            }

            // Mismatched hostname succeeds when verifyHostname=false
            HttpClientConfig noVerifyHostConfig = new HttpClientConfig()
                    .setAutomaticHttpsSharedSecret(SHARED_SECRET)
                    .setVerifyHostname(false);
            try (NettyHttpClient client = new NettyHttpClient("test-no-verify-host", noVerifyHostConfig, java.util.List.of(), Optional.of(ENVIRONMENT), Optional.empty())) {
                StatusResponse response = client.execute(
                        prepareGet().setUri(URI.create("https://localhost:" + port + "/")).build(),
                        createStatusResponseHandler());
                assertThat(response.getStatusCode()).isEqualTo(200);
            }
        }
        finally {
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }
}
