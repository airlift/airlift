package io.airlift.security.mtls;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyPairGeneratorSpi;
import java.security.KeyStore;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.SignatureException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.AlgorithmParameterSpec;
import java.time.Duration;
import java.util.List;

import static com.google.common.base.Throwables.getCausalChain;
import static io.airlift.security.mtls.AutomaticMtls.addCertificateAndKeyForCurrentNode;
import static io.airlift.security.mtls.AutomaticMtls.addClientTrust;
import static io.airlift.security.mtls.AutomaticMtls.addNodeCertificateAndKey;
import static io.airlift.security.mtls.AutomaticMtls.caCertificate;
import static io.airlift.security.mtls.AutomaticMtls.createSSLContext;
import static io.airlift.security.mtls.AutomaticMtls.createTrustManager;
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
    private static final String ENVIRONMENT = "test";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    @Test
    public void testShortSharedSecretIsRejected()
            throws Exception
    {
        String tooShort = "a".repeat(31);
        String minValid = "a".repeat(32);

        // caCertificate does not catch, and the wrapping helpers must also surface the original
        // IllegalArgumentException rather than re-wrapping it in a RuntimeException.
        assertThatThrownBy(() -> caCertificate(tooShort, ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> addClientTrust(tooShort, inMemoryKeyStore(), ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> addCertificateAndKeyForCurrentNode(tooShort, ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> createTrustManager(tooShort, ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        assertThatThrownBy(() -> createSSLContext(tooShort, ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("automatic HTTPS shared secret must be at least 32 characters");

        // Boundary: 32 characters is accepted by all entry points.
        assertThat(caCertificate(minValid, ENVIRONMENT)).isNotNull();
        addClientTrust(minValid, inMemoryKeyStore(), ENVIRONMENT);
        KeyStore keyStore = inMemoryKeyStore();
        assertThat(addCertificateAndKeyForCurrentNode(minValid, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD)).isNotNull();
        assertThat(createTrustManager(minValid, ENVIRONMENT)).isNotNull();
        assertThat(createSSLContext(minValid, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD)).isNotNull();

        // NUL characters must be rejected because HMAC-SHA256 zero-pads keys under 64 bytes.
        String secretWithNul = minValid + "\0";
        assertThatThrownBy(() -> caCertificate(secretWithNul, ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not contain NUL characters");
        assertThatThrownBy(() -> addClientTrust(secretWithNul, inMemoryKeyStore(), ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not contain NUL characters");
        assertThatThrownBy(() -> addCertificateAndKeyForCurrentNode(secretWithNul, ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not contain NUL characters");
    }

    @Test
    public void testLeafIsSignedByDerivedCa()
            throws Exception
    {
        KeyStore keyStore = inMemoryKeyStore();
        X509Certificate leaf = addCertificateAndKeyForCurrentNode(SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD);

        // The leaf is issued by the CA derived from the same secret...
        X509Certificate ca = caCertificate(SHARED_SECRET, ENVIRONMENT);
        assertThat(ca.getPublicKey()).isInstanceOf(ECPublicKey.class);
        assertThat(ca.getBasicConstraints()).isNotEqualTo(-1);
        assertThat(leaf.getPublicKey()).isInstanceOf(ECPublicKey.class);
        assertThat(leaf.getBasicConstraints()).isEqualTo(-1);
        ca.verify(ca.getPublicKey());
        leaf.verify(ca.getPublicKey());

        // ...but not by a CA derived from a different secret.
        assertThatThrownBy(() -> leaf.verify(caCertificate(WRONG_SHARED_SECRET, ENVIRONMENT).getPublicKey()))
                .isInstanceOf(SignatureException.class);
    }

    @Test
    public void testNullKeyManagerPasswordIsAccepted()
    {
        KeyStore keyStore = inMemoryKeyStore();
        addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, keyStore, null, List.of(), List.of("client-address"));
        assertThat(createSSLContext(SHARED_SECRET, ENVIRONMENT, keyStore, null)).isNotNull();
    }

    @Test
    public void testOccupiedCaAliasUsesFreeAlias()
            throws Exception
    {
        KeyStore keyStore = inMemoryKeyStore();
        X509Certificate existingCert = addNodeCertificateAndKey(WRONG_SHARED_SECRET, "existing", keyStore, KEYSTORE_PASSWORD, List.of(), List.of("existing"));
        String occupiedAlias = "airlift-automatic-mtls-ca-" + ENVIRONMENT;
        keyStore.setKeyEntry(
                occupiedAlias,
                keyStore.getKey("existing", KEYSTORE_PASSWORD.toCharArray()),
                KEYSTORE_PASSWORD.toCharArray(),
                keyStore.getCertificateChain("existing"));

        X509Certificate leaf = addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD, List.of(), List.of("node"));
        X509Certificate expectedCa = caCertificate(SHARED_SECRET, ENVIRONMENT);
        assertThat(keyStore.isKeyEntry(occupiedAlias)).isTrue();
        assertThat(keyStore.getCertificate(occupiedAlias)).isEqualTo(existingCert);
        assertThat(keyStore.isCertificateEntry(occupiedAlias + "-1")).isTrue();
        X509Certificate storedCa = (X509Certificate) keyStore.getCertificate(occupiedAlias + "-1");
        assertThat(storedCa.getSubjectX500Principal()).isEqualTo(expectedCa.getSubjectX500Principal());
        assertThat(storedCa.getPublicKey()).isEqualTo(expectedCa.getPublicKey());
        assertThat(keyStore.getCertificate(ENVIRONMENT)).isEqualTo(leaf);

        // Re-running reuses the existing matching CA certificate entry instead of adding another alias.
        addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD, List.of(), List.of("node"));
        assertThat(keyStore.containsAlias(occupiedAlias + "-2")).isFalse();

        // Rotating the secret on a reused keystore replaces the previous automatic CA entry rather than keeping both.
        addNodeCertificateAndKey(WRONG_SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD, List.of(), List.of("node"));
        assertThat(keyStore.containsAlias(occupiedAlias + "-2")).isFalse();
        X509Certificate rotatedCa = (X509Certificate) keyStore.getCertificate(occupiedAlias + "-1");
        assertThat(rotatedCa.getPublicKey()).isEqualTo(caCertificate(WRONG_SHARED_SECRET, ENVIRONMENT).getPublicKey());

        // If the colliding base alias is later removed, rotating again moves to the base alias and removes the stale suffixed entry.
        keyStore.deleteEntry(occupiedAlias);
        addNodeCertificateAndKey(SHARED_SECRET, ENVIRONMENT, keyStore, KEYSTORE_PASSWORD, List.of(), List.of("node"));
        assertThat(keyStore.containsAlias(occupiedAlias + "-1")).isFalse();
        assertThat(keyStore.isCertificateEntry(occupiedAlias)).isTrue();
        assertThat(keyStore.getCertificate(occupiedAlias).getPublicKey())
                .isEqualTo(caCertificate(SHARED_SECRET, ENVIRONMENT).getPublicKey());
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
    @Timeout(30)
    public void testMutualAuthenticationTls13()
            throws Exception
    {
        assertMutualAuthentication("TLSv1.3");
    }

    @Test
    @Timeout(30)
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
                    .newBuilder(URI.create("https://127.0.0.1:%d/hello".formatted(serverPort)))
                    .timeout(REQUEST_TIMEOUT)
                    .build();

            try (HttpClient plainClient = HttpClient.newHttpClient()) {
                assertThatThrownBy(() -> plainClient.send(request, discarding()))
                        .isInstanceOf(SSLHandshakeException.class)
                        .hasRootCauseInstanceOf(CertPathBuilderException.class);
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
                HttpRequest wrongHostRequest = HttpRequest.newBuilder(URI.create("https://localhost:%d/hello".formatted(serverPort)))
                        .timeout(REQUEST_TIMEOUT)
                        .build();
                assertThatThrownBy(() -> authenticatedClient.send(wrongHostRequest, discarding()))
                        .isInstanceOf(SSLHandshakeException.class)
                        .rootCause()
                        .isInstanceOf(CertificateException.class);
            }

            // Trusting the server must not let a client connect without a valid client identity.
            assertClientAuthenticationRejected(createSSLContext(SHARED_SECRET, ENVIRONMENT, inMemoryKeyStore(), KEYSTORE_PASSWORD), request);

            KeyStore wrongClientKeyStore = inMemoryKeyStore();
            addNodeCertificateAndKey(WRONG_SHARED_SECRET, ENVIRONMENT, wrongClientKeyStore, KEYSTORE_PASSWORD, List.of(), List.of("wrong-client"));
            assertClientAuthenticationRejected(createSSLContext(SHARED_SECRET, ENVIRONMENT, wrongClientKeyStore, KEYSTORE_PASSWORD), request);

            // A valid client identity must not bypass verification of the server's CA.
            assertServerAuthenticationRejected(createSSLContext(WRONG_SHARED_SECRET, ENVIRONMENT, clientKeyStore, KEYSTORE_PASSWORD), request);
        }
        finally {
            server.stop(0);
        }
    }

    private static void assertClientAuthenticationRejected(SSLContext context, HttpRequest request)
    {
        try (HttpClient client = HttpClient.newBuilder().sslContext(context).build()) {
            assertThatThrownBy(() -> client.send(request, discarding()))
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(HttpTimeoutException.class)
                    .isNotInstanceOf(ConnectException.class);
        }
    }

    private static void assertServerAuthenticationRejected(SSLContext context, HttpRequest request)
    {
        try (HttpClient client = HttpClient.newBuilder().sslContext(context).build()) {
            assertThatThrownBy(() -> client.send(request, discarding()))
                    .isInstanceOf(IOException.class)
                    .satisfies(e -> assertThat(getCausalChain(e)).anyMatch(SSLException.class::isInstance));
        }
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
