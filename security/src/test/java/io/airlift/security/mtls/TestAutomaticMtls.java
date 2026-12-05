package io.airlift.security.mtls;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyPairGeneratorSpi;
import java.security.KeyStore;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.SignatureException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.EdECPublicKey;
import java.security.spec.AlgorithmParameterSpec;
import java.util.HexFormat;
import java.util.List;

import static io.airlift.security.mtls.AutomaticMtls.addCertificateAndKeyForCurrentNode;
import static io.airlift.security.mtls.AutomaticMtls.addClientTrust;
import static io.airlift.security.mtls.AutomaticMtls.addNodeCertificateAndKey;
import static io.airlift.security.mtls.AutomaticMtls.caCertificate;
import static io.airlift.security.mtls.AutomaticMtls.createSSLContext;
import static io.airlift.security.mtls.AutomaticMtls.inMemoryKeyStore;
import static java.net.http.HttpResponse.BodyHandlers.discarding;
import static java.net.http.HttpResponse.BodyHandlers.ofString;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAutomaticMtls
{
    private static final String KEYSTORE_PASSWORD = "123456";
    private static final String SHARED_SECRET = "shared-secret-value-with-enough-entropy-0123456789";
    private static final String WRONG_SHARED_SECRET = "wrong-secret-value-with-enough-entropy-0123456789";
    private static final String ENVIRONMENT = "commonName";

    @Test
    public void testCaDerivationIsDeterministicAndBoundToEnvironment()
            throws Exception
    {
        // Same secret + same environment must always derive the same CA public key: independently
        // started nodes derive the same CA and therefore trust each other. This is also a "known
        // answer" vector that fails if the derivation algorithm silently changes.
        // Independently checked with PBKDF2-HMAC-SHA256 and OpenSSL's Ed25519 implementation.
        String expectedCaPublicKey = "302a300506032b6570032100847d0acc5e1c68c76e6b7c97a57227e8a2b8417ec5ca8c56dfff2e112b5b533f";
        assertThat(caPublicKeyHex(SHARED_SECRET, "test-environment"))
                .isEqualTo(caPublicKeyHex(SHARED_SECRET, "test-environment"))
                .isEqualTo(expectedCaPublicKey);

        // A different environment (used as the KDF salt) must derive a different CA.
        assertThat(caPublicKeyHex(SHARED_SECRET, "other-environment"))
                .isNotEqualTo(expectedCaPublicKey);
    }

    @Test
    public void testShortSharedSecretIsRejected()
    {
        // caCertificate does not catch, and the wrapping helpers must also surface the original
        // IllegalArgumentException rather than re-wrapping it in a RuntimeException.
        assertThatThrownBy(() -> caCertificate("too-short", ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> addClientTrust("too-short", inMemoryKeyStore(), ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> addCertificateAndKeyForCurrentNode("too-short", ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");
    }

    @Test
    public void testLeafIsSignedByDerivedCa()
            throws Exception
    {
        KeyStore keyStore = inMemoryKeyStore();
        X509Certificate leaf = addCertificateAndKeyForCurrentNode(SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD);

        // The leaf is issued by the CA derived from the same secret...
        X509Certificate ca = caCertificate(SHARED_SECRET, ENVIRONMENT);
        assertThat(ca.getPublicKey()).isInstanceOf(EdECPublicKey.class);
        assertThat(leaf.getPublicKey()).isInstanceOf(ECPublicKey.class);
        assertThat(leaf.getSigAlgName()).isEqualTo("Ed25519");
        assertThat(leaf.getBasicConstraints()).isEqualTo(-1);
        ca.verify(ca.getPublicKey());
        leaf.verify(ca.getPublicKey());

        // ...but not by a CA derived from a different secret.
        assertThatThrownBy(() -> leaf.verify(caCertificate(WRONG_SHARED_SECRET, ENVIRONMENT).getPublicKey()))
                .isInstanceOf(SignatureException.class);
    }

    @Test
    public void testDeterministicKeyDerivationWithHigherPriorityEcProvider()
            throws Exception
    {
        // Register a higher-priority EC KeyPairGenerator provider (like ACCP) that ignores caller-supplied SecureRandom
        Provider provider = new NonDeterministicEcProvider();
        Security.insertProviderAt(provider, 1);
        PublicKey caKeyWithOverride;
        try {
            assertThat(KeyPairGenerator.getInstance("EC").getProvider().getName())
                    .isEqualTo("NonDeterministicEcTestProvider");

            caKeyWithOverride = caCertificate(SHARED_SECRET, ENVIRONMENT).getPublicKey();
        }
        finally {
            Security.removeProvider(provider.getName());
        }

        assertThat(caKeyWithOverride.getEncoded())
                .isEqualTo(caCertificate(SHARED_SECRET, ENVIRONMENT).getPublicKey().getEncoded());
    }

    private static class NonDeterministicEcProvider
            extends Provider
    {
        private NonDeterministicEcProvider()
        {
            super("NonDeterministicEcTestProvider", "1.0", "test");
            putService(new Service(this, "KeyPairGenerator", "EC", NonDeterministicEcKeyPairGenerator.class.getName(), null, null));
        }
    }

    public static class NonDeterministicEcKeyPairGenerator
            extends KeyPairGeneratorSpi
    {
        @Override
        public void initialize(int keysize, SecureRandom random)
        {
            throw new AssertionError("AutomaticMtls must not use non-SunEC EC KeyPairGenerator");
        }

        @Override
        public void initialize(AlgorithmParameterSpec params, SecureRandom random)
        {
            throw new AssertionError("AutomaticMtls must not use non-SunEC EC KeyPairGenerator");
        }

        @Override
        public KeyPair generateKeyPair()
        {
            throw new AssertionError("AutomaticMtls must not use non-SunEC EC KeyPairGenerator");
        }
    }

    @Test
    public void testMutualAuthentication()
            throws Exception
    {
        assertMutualAuthentication("TLSv1.3");
    }

    @Test
    public void testMutualAuthenticationTls12()
            throws Exception
    {
        assertMutualAuthentication("TLSv1.2");
    }

    private static void assertMutualAuthentication(String protocol)
            throws Exception
    {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});

        KeyStore serverKeyStore = inMemoryKeyStore();
        X509Certificate serverCert = addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, serverKeyStore, KEYSTORE_PASSWORD, List.of(loopback), List.of());
        SSLContext serverSSLContext = createSSLContext(SHARED_SECRET, ENVIRONMENT, serverKeyStore, KEYSTORE_PASSWORD);

        KeyStore clientKeyStore = inMemoryKeyStore();
        X509Certificate clientCert = addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, clientKeyStore, KEYSTORE_PASSWORD, List.of(), List.of("client-address"));
        SSLContext clientSSLContext = createSSLContext(SHARED_SECRET, ENVIRONMENT, clientKeyStore, KEYSTORE_PASSWORD);

        // Every node has its own randomly generated leaf key pair.
        assertThat(serverCert).isNotEqualTo(clientCert);
        assertThat(serverCert.getPublicKey()).isNotEqualTo(clientCert.getPublicKey());

        HttpsServer server = HttpsServer.create(new InetSocketAddress(loopback, 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSSLContext)
        {
            @Override
            public void configure(HttpsParameters params)
            {
                SSLParameters parameters = serverSSLContext.getDefaultSSLParameters();
                parameters.setProtocols(new String[] {protocol});
                parameters.setNeedClientAuth(true);
                params.setSSLParameters(parameters);
            }
        });

        server.createContext("/hello", new HelloWorldHandler());
        server.setExecutor(null);
        server.start();

        try {
            int serverPort = server.getAddress().getPort();

            HttpRequest request = HttpRequest
                    .newBuilder(new URI("https://127.0.0.1:%d/hello".formatted(serverPort)))
                    .GET()
                    .build();

            try (HttpClient plainClient = HttpClient.newBuilder().build()) {
                assertThatThrownBy(() -> plainClient.send(request, discarding()).statusCode())
                        .isInstanceOf(SSLHandshakeException.class)
                        .hasMessageContaining("unable to find valid certification path to requested target");
            }

            try (HttpClient authenticatedClient = HttpClient.newBuilder().sslContext(clientSSLContext).build()) {
                HttpResponse<String> response = authenticatedClient.send(request, ofString());
                assertThat(response.statusCode())
                        .isEqualTo(200);
                assertThat(response.sslSession().orElseThrow().getProtocol()).isEqualTo(protocol);
                assertThat(response.body())
                        .isEqualTo("Hello, client serial: " + clientCert.getSerialNumber() + ", server serial " + serverCert.getSerialNumber() + ", san dns: [[2, client-address]]");

                // Fails hostname verification: the server leaf has no SAN matching localhost. Assert on
                // the exception type rather than the message, which varies across JDK/provider versions.
                assertThatThrownBy(() -> authenticatedClient.send(HttpRequest.newBuilder(new URI("https://localhost:%d/hello".formatted(serverPort))).GET().build(), discarding()))
                        .isInstanceOf(SSLHandshakeException.class)
                        .rootCause()
                        .isInstanceOf(CertificateException.class);
            }

            // Trusting the server must not let a client connect without a valid client identity.
            assertAuthenticationRejected(createSSLContext(SHARED_SECRET, ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD), request);

            KeyStore wrongClientKeyStore = inMemoryKeyStore();
            addNodeCertificateAndKey(WRONG_SHARED_SECRET, ENVIRONMENT, wrongClientKeyStore, KEYSTORE_PASSWORD, List.of(), List.of("wrong-client"));
            assertAuthenticationRejected(createSSLContext(SHARED_SECRET, ENVIRONMENT, wrongClientKeyStore, KEYSTORE_PASSWORD), request);

            // A valid client identity must not bypass verification of the server's CA.
            assertAuthenticationRejected(createSSLContext(WRONG_SHARED_SECRET, ENVIRONMENT, clientKeyStore, KEYSTORE_PASSWORD), request);
            assertAuthenticationRejected(createSSLContext(SHARED_SECRET, "other-environment", clientKeyStore, KEYSTORE_PASSWORD), request);
        }
        finally {
            server.stop(0);
        }
    }

    private static void assertAuthenticationRejected(SSLContext context, HttpRequest request)
            throws Exception
    {
        try (HttpClient client = HttpClient.newBuilder().sslContext(context).build()) {
            assertThatThrownBy(() -> client.send(request, discarding()))
                    .isInstanceOf(IOException.class);
        }
    }

    private static String caPublicKeyHex(String sharedSecret, String environment)
            throws Exception
    {
        return HexFormat.of().formatHex(caCertificate(sharedSecret, environment).getPublicKey().getEncoded());
    }

    private static class HelloWorldHandler
            implements HttpHandler
    {
        @Override
        public void handle(HttpExchange exchange)
                throws IOException
        {
            try {
                if (exchange instanceof HttpsExchange httpsExchange) {
                    X509Certificate peerCertificates = (X509Certificate) httpsExchange.getSSLSession().getPeerCertificates()[0];
                    X509Certificate localCertificates = (X509Certificate) httpsExchange.getSSLSession().getLocalCertificates()[0];
                    String response = "Hello, client serial: " + peerCertificates.getSerialNumber() + ", server serial " + localCertificates.getSerialNumber() + ", san dns: " + peerCertificates.getSubjectAlternativeNames();
                    exchange.sendResponseHeaders(200, response.length());
                    exchange.getResponseBody().write(response.getBytes(UTF_8));
                    exchange.close();
                    return;
                }
                exchange.sendResponseHeaders(400, 0);
                exchange.getResponseBody().write("Not in SSL".getBytes(UTF_8));
                exchange.close();
            }
            catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().write(("Error: " + e.getMessage()).getBytes(UTF_8));
                exchange.close();
            }
        }
    }
}
