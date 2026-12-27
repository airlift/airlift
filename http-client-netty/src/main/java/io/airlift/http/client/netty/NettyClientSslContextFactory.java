package io.airlift.http.client.netty;

import com.google.common.net.InetAddresses;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.security.pem.PemReader;
import io.airlift.security.ssl.OpenSslEd25519KeyManager;
import io.airlift.security.ssl.OpenSslEd25519TrustManager;
import io.airlift.security.ssl.TlsCipherSuites;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static io.airlift.security.mtls.AutomaticMtls.addClientTrust;

final class NettyClientSslContextFactory
{
    private static final int TLS_WRAP_DATA_SIZE = 64 * 1024;
    private static final String PREFERRED_TLS13_CIPHER = "TLS_AES_128_GCM_SHA256";

    private NettyClientSslContextFactory() {}

    static SslContext createSslContext(
            HttpClientConfig config,
            Optional<String> environment,
            boolean http2Alpn)
    {
        try {
            KeyManagerFactory kmf = buildKeyManagerFactory(config);
            TrustManagerFactory tmf = buildTrustManagerFactory(config, environment);

            List<String> included = config.getHttpsIncludedCipherSuites();
            List<String> excluded = config.getHttpsExcludedCipherSuites();
            SslProvider provider = selectSslProvider(included, excluded, config.getSecureRandomAlgorithm());
            List<String> effectiveCiphers = computeEffectiveCiphers(provider, included, excluded);

            ApplicationProtocolConfig alpnConfig = http2Alpn
                    ? new ApplicationProtocolConfig(
                    Protocol.ALPN,
                    SelectorFailureBehavior.NO_ADVERTISE,
                    SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2,
                    ApplicationProtocolNames.HTTP_1_1)
                    : null;

            if (config.getSecureRandomAlgorithm() != null) {
                SSLContext jdkCtx = SSLContext.getInstance("TLS");
                SecureRandom secureRandom = SecureRandom.getInstance(config.getSecureRandomAlgorithm());
                KeyManager[] kms = kmf != null ? kmf.getKeyManagers() : null;
                TrustManager[] tms = tmf != null ? tmf.getTrustManagers() : null;
                jdkCtx.init(kms, tms, secureRandom);
                return new JdkSslContext(
                        jdkCtx,
                        true,
                        effectiveCiphers,
                        SupportedCipherSuiteFilter.INSTANCE,
                        alpnConfig,
                        ClientAuth.NONE,
                        null,
                        false);
            }

            SslContextBuilder builder = SslContextBuilder.forClient()
                    .sslProvider(provider);
            if (kmf != null) {
                if (provider == SslProvider.OPENSSL) {
                    X509ExtendedKeyManager wrappedKeyManager = OpenSslEd25519KeyManager.wrap(kmf);
                    if (wrappedKeyManager != null) {
                        builder.keyManager(wrappedKeyManager);
                    }
                    else {
                        builder.keyManager(kmf);
                    }
                }
                else {
                    builder.keyManager(kmf);
                }
            }
            if (provider == SslProvider.OPENSSL) {
                X509ExtendedTrustManager wrappedTrustManager = OpenSslEd25519TrustManager.wrapOrDefault(tmf);
                if (wrappedTrustManager != null) {
                    builder.trustManager(wrappedTrustManager);
                }
                else if (tmf != null) {
                    builder.trustManager(tmf);
                }
            }
            else if (tmf != null) {
                builder.trustManager(tmf);
            }
            if (effectiveCiphers != null) {
                builder.ciphers(effectiveCiphers, SupportedCipherSuiteFilter.INSTANCE);
                if (provider == SslProvider.OPENSSL && !hasTls13Cipher(effectiveCiphers)) {
                    builder.protocols("TLSv1.2");
                }
            }
            if (alpnConfig != null) {
                builder.applicationProtocolConfig(alpnConfig);
            }
            return builder.build();
        }
        catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Failed to create Netty client SslContext", e);
        }
    }

    static SslHandler createSslHandler(
            SslContext sslContext,
            ByteBufAllocator allocator,
            String peerHost,
            int peerPort,
            boolean verifyHostname)
    {
        String normalizedHost = stripBrackets(peerHost);
        SslHandler handler = sslContext.newHandler(allocator, normalizedHost, peerPort);
        handler.setWrapDataSize(TLS_WRAP_DATA_SIZE);
        SSLEngine engine = handler.engine();
        SSLParameters params = engine.getSSLParameters();
        if (verifyHostname) {
            params.setEndpointIdentificationAlgorithm("HTTPS");
        }
        else {
            // JDK SSLEngine.setSSLParameters treats null as "leave unchanged"; "" disables verification
            params.setEndpointIdentificationAlgorithm("");
        }
        if (normalizedHost != null && !normalizedHost.isEmpty() && !InetAddresses.isInetAddress(normalizedHost)) {
            params.setServerNames(List.<SNIServerName>of(new SNIHostName(normalizedHost)));
        }
        else {
            params.setServerNames(List.of());
        }
        engine.setSSLParameters(params);
        return handler;
    }

    private static String stripBrackets(String host)
    {
        if (host != null && host.length() >= 2 && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static KeyManagerFactory buildKeyManagerFactory(HttpClientConfig config)
            throws GeneralSecurityException, IOException
    {
        if (config.getKeyStorePath() == null) {
            return null;
        }
        File keyStoreFile = new File(config.getKeyStorePath());
        String password = config.getKeyStorePassword();
        KeyStore keyStore;
        if (PemReader.isPem(keyStoreFile)) {
            keyStore = PemReader.loadKeyStore(keyStoreFile, keyStoreFile, Optional.ofNullable(password));
        }
        else {
            keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            try (InputStream in = new FileInputStream(keyStoreFile)) {
                keyStore.load(in, password != null ? password.toCharArray() : null);
            }
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        // PemReader stores private keys with empty password
        char[] keyPassword = PemReader.isPem(keyStoreFile)
                ? new char[0]
                : (password != null ? password.toCharArray() : new char[0]);
        kmf.init(keyStore, keyPassword);
        return kmf;
    }

    private static TrustManagerFactory buildTrustManagerFactory(HttpClientConfig config, Optional<String> environment)
            throws GeneralSecurityException, IOException
    {
        KeyStore trustStore = null;
        if (config.getTrustStorePath() != null) {
            File trustStoreFile = new File(config.getTrustStorePath());
            if (PemReader.isPem(trustStoreFile)) {
                trustStore = PemReader.loadTrustStore(trustStoreFile);
            }
            else {
                trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
                char[] password = config.getTrustStorePassword() != null
                        ? config.getTrustStorePassword().toCharArray()
                        : null;
                try (InputStream in = new FileInputStream(trustStoreFile)) {
                    trustStore.load(in, password);
                }
            }
        }
        else if (config.getAutomaticHttpsSharedSecret() != null) {
            trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
        }

        if (config.getAutomaticHttpsSharedSecret() != null) {
            addClientTrust(config.getAutomaticHttpsSharedSecret(), trustStore, environment.orElseThrow(
                    () -> new IllegalStateException("environment is required for automatic HTTPS")));
        }

        if (trustStore == null) {
            return null;
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        return tmf;
    }

    private static SslProvider selectSslProvider(List<String> included, List<String> excluded, String secureRandomAlgorithm)
    {
        if (secureRandomAlgorithm != null || !OpenSsl.isAvailable()) {
            return SslProvider.JDK;
        }
        if (included.isEmpty() && excluded.isEmpty()) {
            return SslProvider.JDK;
        }
        if (!included.isEmpty() && TlsCipherSuites.anyIncludeMatchesNone(OpenSsl.availableJavaCipherSuites(), included)) {
            return SslProvider.JDK;
        }
        return SslProvider.OPENSSL;
    }

    private static List<String> computeEffectiveCiphers(SslProvider provider, List<String> included, List<String> excluded)
            throws GeneralSecurityException
    {
        if (included.isEmpty() && excluded.isEmpty()) {
            if (provider == SslProvider.JDK) {
                return Arrays.asList(SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
            }
            return null;
        }

        List<String> available;
        if (provider == SslProvider.OPENSSL) {
            available = List.copyOf(OpenSsl.availableJavaCipherSuites());
        }
        else {
            SSLContext defaultContext = SSLContext.getDefault();
            available = !included.isEmpty()
                    ? Arrays.asList(defaultContext.getSupportedSSLParameters().getCipherSuites())
                    : Arrays.asList(defaultContext.getDefaultSSLParameters().getCipherSuites());
        }

        return TlsCipherSuites.expandAndFilter(available, included, excluded, PREFERRED_TLS13_CIPHER, provider.name());
    }

    private static boolean hasTls13Cipher(List<String> ciphers)
    {
        for (String cipher : ciphers) {
            if (cipher.startsWith("TLS_AES_") || cipher.startsWith("TLS_CHACHA20_")) {
                return true;
            }
        }
        return false;
    }
}
