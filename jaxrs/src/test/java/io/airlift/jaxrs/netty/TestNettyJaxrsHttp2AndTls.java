package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyJaxrsHttp2AndTls
{
    private NettyHttpServer server;
    private HttpClient tlsClient;

    public record PingDto(String id, String mode) {}

    @Path("/v1/ping")
    public static class PingResource
    {
        @GET
        @Path("/{id}")
        @NonBlocking
        @Produces(MediaType.APPLICATION_JSON)
        public PingDto ping(@PathParam("id") String id)
        {
            return new PingDto(id, "fast-path");
        }
    }

    @BeforeAll
    void setUp()
            throws Exception
    {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();
        X509Certificate cert = generateSelfSignedCert(keyPair);
        SslContext serverSslContext = buildServerSslContext(
                keyPair.getPrivate(),
                new X509Certificate[] {cert},
                true,
                true);

        JaxrsRouter router = JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(new PingResource()));
        this.server = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setHttpsEnabled(true),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.of(new HttpsConfig().setHttpsPort(0)),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.of(config -> new NettyJaxrsHandler(router, config)),
                Optional.of(serverSslContext),
                List.of(),
                Optional.empty());
        this.server.start();

        SSLContext clientSsl = SSLContext.getInstance("TLS");
        clientSsl.init(null, new TrustManager[] {trustAllManager()}, new SecureRandom());
        this.tlsClient = HttpClient.newBuilder()
                .sslContext(clientSsl)
                .version(Version.HTTP_2)
                .build();
    }

    @AfterAll
    void tearDown()
    {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testCleartextHttp2Upgrade()
            throws Exception
    {
        HttpResponse<String> h2cResponse = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/h2c"))
                        .version(Version.HTTP_2)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(h2cResponse.statusCode()).isEqualTo(200);
        assertThat(h2cResponse.version()).isEqualTo(Version.HTTP_2);
        assertThat(h2cResponse.body()).isEqualTo("{\"id\":\"h2c\",\"mode\":\"fast-path\"}");
    }

    @Test
    void testHttpsHttp2WithAlpnAndBoringSsl()
            throws Exception
    {
        assumeTrue(OpenSsl.isAvailable(), "OpenSSL native library unavailable");

        HttpResponse<String> h2Response = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpsUri().resolve("/v1/ping/tls"))
                        .version(Version.HTTP_2)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(h2Response.statusCode()).isEqualTo(200);
        assertThat(h2Response.version()).isEqualTo(Version.HTTP_2);
        assertThat(h2Response.body()).isEqualTo("{\"id\":\"tls\",\"mode\":\"fast-path\"}");
    }

    private static SslContext buildServerSslContext(PrivateKey privateKey, X509Certificate[] certChain, boolean http2Enabled, boolean preferOpenSsl)
            throws Exception
    {
        SslProvider provider = (preferOpenSsl && OpenSsl.isAvailable()) ? SslProvider.OPENSSL : SslProvider.JDK;
        SslContextBuilder builder = SslContextBuilder.forServer(privateKey, certChain)
                .sslProvider(provider)
                .ciphers(null, SupportedCipherSuiteFilter.INSTANCE);
        if (http2Enabled) {
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    Protocol.ALPN,
                    SelectorFailureBehavior.NO_ADVERTISE,
                    SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2,
                    ApplicationProtocolNames.HTTP_1_1));
        }
        return builder.build();
    }

    private static X509Certificate generateSelfSignedCert(KeyPair keyPair)
            throws Exception
    {
        Instant now = Instant.now();
        X500Name subject = new X500Name("CN=localhost");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject,
                BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minus(1, ChronoUnit.HOURS)),
                Date.from(now.plus(1, ChronoUnit.DAYS)),
                subject,
                keyPair.getPublic());
        builder.addExtension(
                Extension.subjectAlternativeName,
                false,
                new GeneralNames(new GeneralName[] {
                        new GeneralName(GeneralName.iPAddress, "127.0.0.1"),
                        new GeneralName(GeneralName.dNSName, "localhost"),
                }));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509CertificateHolder holder = builder.build(signer);
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    private static X509TrustManager trustAllManager()
    {
        return new X509TrustManager()
        {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers()
            {
                return new X509Certificate[0];
            }
        };
    }
}
