package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpsConfig;
import io.airlift.log.Logger;
import io.airlift.security.pem.PemReader;
import io.airlift.security.ssl.OpenSslEd25519KeyManager;
import io.airlift.security.ssl.OpenSslEd25519TrustManager;
import io.airlift.security.ssl.TlsCipherSuites;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelHandler;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.util.DomainWildcardMappingBuilder;
import io.netty.util.Mapping;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.security.auth.x500.X500Principal;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.security.mtls.AutomaticMtls.addCertificateAndKeyForCurrentNode;
import static java.time.ZoneOffset.UTC;
import static java.time.temporal.ChronoUnit.DAYS;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

public final class ReloadableNettySslContext
{
    private static final Logger log = Logger.get(ReloadableNettySslContext.class);

    private final HttpsConfig config;
    private final String environment;
    private final ClientCertificate clientCertificate;
    private final Optional<FileWatch> keystoreWatch;
    private final Optional<FileWatch> trustStoreWatch;
    private final AtomicReference<LoadedContext> currentContext = new AtomicReference<>();
    private final AtomicLong reloadAttemptCount = new AtomicLong();
    private ScheduledFuture<?> refreshFuture;

    public ReloadableNettySslContext(
            HttpsConfig config,
            String environment,
            ClientCertificate clientCertificate,
            ScheduledExecutorService scheduler)
    {
        this.config = requireNonNull(config, "config is null");
        this.environment = requireNonNull(environment, "environment is null");
        this.clientCertificate = requireNonNull(clientCertificate, "clientCertificate is null");
        this.keystoreWatch = Optional.ofNullable(config.getKeystorePath()).map(File::new).map(FileWatch::new);
        this.trustStoreWatch = Optional.ofNullable(config.getTrustStorePath()).map(File::new).map(FileWatch::new);

        this.currentContext.set(buildContext());

        if (scheduler != null) {
            startRefresh(scheduler);
        }
    }

    public synchronized void startRefresh(ScheduledExecutorService scheduler)
    {
        requireNonNull(scheduler, "scheduler is null");
        stopRefresh();
        long refreshMs = config.getSslContextRefreshTime().toMillis();
        if (refreshMs > 0 && (keystoreWatch.isPresent() || trustStoreWatch.isPresent())) {
            this.refreshFuture = scheduler.scheduleWithFixedDelay(this::reloadIfChanged, refreshMs, refreshMs, MILLISECONDS);
        }
    }

    public synchronized void stopRefresh()
    {
        if (refreshFuture != null) {
            refreshFuture.cancel(false);
            refreshFuture = null;
        }
    }

    private static final int TLS_WRAP_DATA_SIZE = 64 * 1024;
    private static final String PREFERRED_TLS13_CIPHER = "TLS_AES_128_GCM_SHA256";

    public ChannelHandler newSslHandler(ByteBufAllocator allocator)
    {
        LoadedContext loaded = currentContext.get();
        if (loaded.sniMapping() != null) {
            return new SniHandler(loaded.sniMapping())
            {
                @Override
                protected SslHandler newSslHandler(SslContext context, ByteBufAllocator alloc)
                {
                    SslHandler handler = super.newSslHandler(context, alloc);
                    handler.setWrapDataSize(TLS_WRAP_DATA_SIZE);
                    return handler;
                }
            };
        }
        SslHandler handler = loaded.defaultContext().newHandler(allocator);
        handler.setWrapDataSize(TLS_WRAP_DATA_SIZE);
        return handler;
    }

    public List<X509Certificate> getCertificates()
    {
        return currentContext.get().certificates();
    }

    public Long getDaysUntilCertificateExpiration()
    {
        return getCertificates().stream()
                .map(X509Certificate::getNotAfter)
                .map(date -> ZonedDateTime.ofInstant(date.toInstant(), UTC))
                .map(expiration -> DAYS.between(ZonedDateTime.now(UTC), expiration))
                .min(Long::compareTo)
                .orElse(null);
    }

    public long getReloadAttemptCount()
    {
        return reloadAttemptCount.get();
    }

    private void reloadIfChanged()
    {
        boolean changed = false;
        try {
            changed = keystoreWatch.map(FileWatch::hasChanged).orElse(false)
                    || trustStoreWatch.map(FileWatch::hasChanged).orElse(false);
            if (changed) {
                LoadedContext rebuilt = buildContext();
                currentContext.set(rebuilt);
                log.info("Reloaded Netty SSL context");
            }
        }
        catch (Throwable t) {
            log.error(t, "Unable to reload Netty SSL context");
        }
        finally {
            if (changed) {
                reloadAttemptCount.incrementAndGet();
            }
        }
    }

    private LoadedContext buildContext()
    {
        try {
            KeyStore keyStore = loadKeyStore(
                    keystoreWatch.map(FileWatch::getFile),
                    config.getKeystorePassword(),
                    config.getKeyManagerPassword(),
                    config.getKeystoreType());

            String keyPassword = config.getKeyManagerPassword() != null
                    ? config.getKeyManagerPassword()
                    : (config.getKeystorePassword() != null ? config.getKeystorePassword() : "");

            if (config.getAutomaticHttpsSharedSecret() != null) {
                addCertificateAndKeyForCurrentNode(config.getAutomaticHttpsSharedSecret(), environment, keyStore, keyPassword);
            }

            List<X509Certificate> certificates = extractCertificates(keyStore);

            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, keyPassword.toCharArray());
            X509ExtendedKeyManager baseKeyManager = extractKeyManager(kmf);

            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            if (trustStoreWatch.isPresent()) {
                KeyStore trustStore = loadTrustStore(
                        trustStoreWatch.orElseThrow().getFile(),
                        config.getTrustStorePassword(),
                        config.getTrustStoreType());
                tmf.init(trustStore);
            }
            else {
                tmf.init(keyStore);
            }

            List<String> included = config.getHttpsIncludedCipherSuites();
            List<String> excluded = config.getHttpsExcludedCipherSuites();
            SslProvider provider = selectSslProvider(included, excluded, config.getSecureRandomAlgorithm());
            List<String> effectiveCiphers = computeEffectiveCiphers(provider, included, excluded);
            if (provider == SslProvider.OPENSSL && effectiveCiphers != null && hasTls13Cipher(effectiveCiphers) && restrictsTls13Ciphers(effectiveCiphers)) {
                // BoringSSL ignores per-cipher TLSv1.3 filtering and always enables all default TLSv1.3 ciphers.
                provider = SslProvider.JDK;
                effectiveCiphers = computeEffectiveCiphers(provider, included, excluded);
            }

            List<String> keyAliases = extractKeyAliases(keyStore);
            if (keyAliases.size() <= 1) {
                SslContext single = buildSingleSslContext(baseKeyManager, tmf, provider, effectiveCiphers);
                return new LoadedContext(single, null, certificates);
            }

            // Multi-certificate keystore: group all aliases per host pattern (preserving RSA + EC coexistence)
            Map<String, List<String>> hostAliases = new LinkedHashMap<>();
            List<String> noSanAliases = new ArrayList<>();
            for (String alias : keyAliases) {
                X509Certificate[] chain = baseKeyManager.getCertificateChain(alias);
                if (chain == null || chain.length == 0) {
                    continue;
                }
                if (!hasSubjectAlternativeNames(chain[0])) {
                    noSanAliases.add(alias);
                }
                for (String hostPattern : extractHostPatterns(chain[0])) {
                    hostAliases.computeIfAbsent(hostPattern, _ -> new ArrayList<>()).add(alias);
                }
            }

            List<String> defaultAliases = !noSanAliases.isEmpty() ? noSanAliases : keyAliases;
            X509ExtendedKeyManager defaultKm = new MultiAliasKeyManager(baseKeyManager, defaultAliases);
            SslContext defaultContext = buildSingleSslContext(defaultKm, tmf, provider, effectiveCiphers);

            DomainWildcardMappingBuilder<SslContext> mappingBuilder = new DomainWildcardMappingBuilder<>(defaultContext);
            for (Map.Entry<String, List<String>> entry : hostAliases.entrySet()) {
                X509ExtendedKeyManager hostKm = new MultiAliasKeyManager(baseKeyManager, entry.getValue());
                SslContext hostCtx = buildSingleSslContext(hostKm, tmf, provider, effectiveCiphers);
                mappingBuilder.add(entry.getKey(), hostCtx);
            }
            return new LoadedContext(defaultContext, mappingBuilder.build(), certificates);
        }
        catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Failed to build Netty SslContext from HttpsConfig", e);
        }
    }

    private SslContext buildSingleSslContext(
            X509ExtendedKeyManager keyManager,
            TrustManagerFactory tmf,
            SslProvider provider,
            List<String> effectiveCiphers)
            throws GeneralSecurityException, IOException
    {
        ClientAuth clientAuth = switch (clientCertificate) {
            case NONE -> ClientAuth.NONE;
            case REQUESTED -> ClientAuth.OPTIONAL;
            case REQUIRED -> ClientAuth.REQUIRE;
        };
        ApplicationProtocolConfig alpnConfig = new ApplicationProtocolConfig(
                Protocol.ALPN,
                SelectorFailureBehavior.NO_ADVERTISE,
                SelectedListenerFailureBehavior.ACCEPT,
                ApplicationProtocolNames.HTTP_2,
                ApplicationProtocolNames.HTTP_1_1);
        long sessionTimeoutSeconds = config.getSslSessionTimeout().roundTo(SECONDS);

        if (config.getSecureRandomAlgorithm() != null) {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            SecureRandom secureRandom = SecureRandom.getInstance(config.getSecureRandomAlgorithm());
            sslContext.init(new KeyManager[] {keyManager}, tmf.getTrustManagers(), secureRandom);
            if (config.getSslSessionCacheSize() > 0) {
                sslContext.getServerSessionContext().setSessionCacheSize(config.getSslSessionCacheSize());
            }
            if (sessionTimeoutSeconds > 0) {
                sslContext.getServerSessionContext().setSessionTimeout((int) Math.min(Integer.MAX_VALUE, sessionTimeoutSeconds));
            }
            return new JdkSslContext(
                    sslContext,
                    false,
                    effectiveCiphers,
                    SupportedCipherSuiteFilter.INSTANCE,
                    alpnConfig,
                    clientAuth,
                    null,
                    false);
        }

        X509ExtendedKeyManager effectiveKeyManager = provider == SslProvider.OPENSSL
                ? OpenSslEd25519KeyManager.wrap(keyManager)
                : keyManager;
        SslContextBuilder builder = SslContextBuilder.forServer(effectiveKeyManager)
                .sslProvider(provider)
                .sessionCacheSize(config.getSslSessionCacheSize())
                .sessionTimeout(sessionTimeoutSeconds)
                .clientAuth(clientAuth);
        if (provider == SslProvider.OPENSSL) {
            javax.net.ssl.X509ExtendedTrustManager wrappedTrustManager = OpenSslEd25519TrustManager.wrap(tmf);
            if (wrappedTrustManager != null) {
                builder.trustManager(wrappedTrustManager);
            }
            else {
                builder.trustManager(tmf);
            }
        }
        else {
            builder.trustManager(tmf);
        }

        if (effectiveCiphers != null) {
            builder.ciphers(effectiveCiphers, SupportedCipherSuiteFilter.INSTANCE);
            if (provider == SslProvider.OPENSSL && !hasTls13Cipher(effectiveCiphers)) {
                builder.protocols("TLSv1.2");
            }
        }

        builder.applicationProtocolConfig(alpnConfig);
        return builder.build();
    }

    private static SslProvider selectSslProvider(List<String> included, List<String> excluded, String secureRandomAlgorithm)
    {
        if (secureRandomAlgorithm != null || !OpenSsl.isAvailable()) {
            return SslProvider.JDK;
        }
        if (included.isEmpty() && excluded.isEmpty()) {
            // Caller explicitly cleared excluded ciphers (may expect JDK DHE/CBC ciphers)
            return SslProvider.JDK;
        }
        if (!included.isEmpty() && TlsCipherSuites.anyIncludeMatchesNone(OpenSsl.availableJavaCipherSuites(), included)) {
            // Fall back to JDK TLS if any include pattern matches no BoringSSL cipher (e.g., DHE)
            return SslProvider.JDK;
        }
        return SslProvider.OPENSSL;
    }

    private static List<String> computeEffectiveCiphers(SslProvider provider, List<String> included, List<String> excluded)
            throws GeneralSecurityException
    {
        if (included.isEmpty() && excluded.isEmpty()) {
            if (provider == SslProvider.JDK) {
                SSLContext defaultContext = SSLContext.getDefault();
                return Arrays.asList(defaultContext.getDefaultSSLParameters().getCipherSuites());
            }
            return null;
        }

        Collection<String> available;
        if (provider == SslProvider.OPENSSL) {
            available = OpenSsl.availableJavaCipherSuites();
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
            if (isTls13Cipher(cipher)) {
                return true;
            }
        }
        return false;
    }

    private static boolean restrictsTls13Ciphers(List<String> effectiveCiphers)
    {
        for (String cipher : OpenSsl.availableJavaCipherSuites()) {
            if (isTls13Cipher(cipher) && !effectiveCiphers.contains(cipher)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTls13Cipher(String cipher)
    {
        return cipher.startsWith("TLS_AES_") || cipher.startsWith("TLS_CHACHA20_");
    }

    private static X509ExtendedKeyManager extractKeyManager(KeyManagerFactory kmf)
    {
        for (KeyManager km : kmf.getKeyManagers()) {
            if (km instanceof X509ExtendedKeyManager x509) {
                return x509;
            }
        }
        throw new IllegalStateException("No X509ExtendedKeyManager found");
    }

    private static List<String> extractKeyAliases(KeyStore keyStore)
            throws GeneralSecurityException
    {
        List<String> keyAliases = new ArrayList<>();
        Enumeration<String> aliases = keyStore.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (keyStore.isKeyEntry(alias)) {
                keyAliases.add(alias);
            }
        }
        return keyAliases;
    }

    private static boolean hasSubjectAlternativeNames(X509Certificate cert)
    {
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            return sans != null && !sans.isEmpty();
        }
        catch (CertificateParsingException ignored) {
            return false;
        }
    }

    private static Set<String> extractHostPatterns(X509Certificate cert)
    {
        Set<String> hosts = new LinkedHashSet<>();
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> san : sans) {
                    if (san.size() >= 2 && san.get(0) instanceof Integer type && type == 2 && san.get(1) instanceof String dns) {
                        hosts.add(dns.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        catch (CertificateParsingException ignored) {
        }
        String cn = extractCn(cert.getSubjectX500Principal());
        if (cn != null && !cn.isBlank() && !cn.contains(" ")) {
            hosts.add(cn.toLowerCase(Locale.ROOT));
        }
        return hosts;
    }

    static String extractCn(X500Principal principal)
    {
        try {
            LdapName ldapName = new LdapName(principal.getName(X500Principal.RFC2253));
            for (Rdn rdn : ldapName.getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType()) && rdn.getValue() != null) {
                    return rdn.getValue().toString();
                }
            }
        }
        catch (InvalidNameException ignored) {
        }
        return null;
    }

    private static List<X509Certificate> extractCertificates(KeyStore keyStore)
            throws GeneralSecurityException
    {
        List<X509Certificate> result = new ArrayList<>();
        Enumeration<String> aliases = keyStore.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            Certificate cert = keyStore.getCertificate(alias);
            if (cert instanceof X509Certificate x509) {
                result.add(x509);
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static KeyStore loadKeyStore(Optional<File> keystoreFile, String keystorePassword, String keyManagerPassword, String keystoreType)
            throws GeneralSecurityException, IOException
    {
        if (keystoreFile.isEmpty()) {
            KeyStore empty = KeyStore.getInstance(keystoreType);
            empty.load(null, new char[0]);
            return empty;
        }
        File file = keystoreFile.orElseThrow();
        if (PemReader.isPem(file)) {
            if (keyManagerPassword != null) {
                throw new IllegalArgumentException("key manager password is not allowed with a PEM keystore");
            }
            return PemReader.loadKeyStore(file, file, Optional.ofNullable(keystorePassword), true);
        }
        KeyStore keyStore = KeyStore.getInstance(keystoreType);
        try (InputStream in = Files.newInputStream(file.toPath())) {
            keyStore.load(in, keystorePassword == null ? null : keystorePassword.toCharArray());
        }
        return keyStore;
    }

    private static KeyStore loadTrustStore(File trustStoreFile, String trustStorePassword, String trustStoreType)
            throws GeneralSecurityException, IOException
    {
        if (PemReader.isPem(trustStoreFile)) {
            return PemReader.loadTrustStore(trustStoreFile);
        }
        KeyStore trustStore = KeyStore.getInstance(trustStoreType);
        try (InputStream in = Files.newInputStream(trustStoreFile.toPath())) {
            trustStore.load(in, trustStorePassword == null ? null : trustStorePassword.toCharArray());
        }
        return trustStore;
    }

    private record LoadedContext(SslContext defaultContext, Mapping<String, SslContext> sniMapping, List<X509Certificate> certificates) {}

    private static final class MultiAliasKeyManager
            extends X509ExtendedKeyManager
    {
        private final X509ExtendedKeyManager delegate;
        private final Set<String> allowedAliases;

        MultiAliasKeyManager(X509ExtendedKeyManager delegate, List<String> allowedAliases)
        {
            this.delegate = delegate;
            this.allowedAliases = new LinkedHashSet<>(allowedAliases);
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers)
        {
            return filterAliases(delegate.getClientAliases(keyType, issuers));
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket)
        {
            if (keyType == null) {
                return null;
            }
            for (String kt : keyType) {
                String[] matches = getClientAliases(kt, issuers);
                if (matches != null && matches.length > 0) {
                    return matches[0];
                }
            }
            return null;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers)
        {
            return filterAliases(delegate.getServerAliases(keyType, issuers));
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket)
        {
            String[] matches = getServerAliases(keyType, issuers);
            return (matches != null && matches.length > 0) ? matches[0] : null;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine)
        {
            String[] matches = getServerAliases(keyType, issuers);
            return (matches != null && matches.length > 0) ? matches[0] : null;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine)
        {
            return chooseClientAlias(keyType, issuers, null);
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias)
        {
            return delegate.getCertificateChain(alias);
        }

        @Override
        public PrivateKey getPrivateKey(String alias)
        {
            return delegate.getPrivateKey(alias);
        }

        private String[] filterAliases(String[] candidates)
        {
            if (candidates == null || candidates.length == 0) {
                return null;
            }
            List<String> filtered = new ArrayList<>();
            for (String candidate : candidates) {
                if (allowedAliases.contains(candidate)) {
                    filtered.add(candidate);
                }
            }
            return filtered.isEmpty() ? null : filtered.toArray(String[]::new);
        }
    }

    private static final class FileWatch
    {
        private final File file;
        private volatile byte[] lastDigest;

        FileWatch(File file)
        {
            this.file = requireNonNull(file, "file is null");
            this.lastDigest = computeDigest(file);
        }

        File getFile()
        {
            return file;
        }

        boolean hasChanged()
        {
            byte[] current = computeDigest(file);
            if (!Arrays.equals(lastDigest, current)) {
                lastDigest = current;
                return true;
            }
            return false;
        }

        private static byte[] computeDigest(File file)
        {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                return digest.digest(Files.readAllBytes(file.toPath()));
            }
            catch (GeneralSecurityException | IOException e) {
                return new byte[0];
            }
        }
    }
}
