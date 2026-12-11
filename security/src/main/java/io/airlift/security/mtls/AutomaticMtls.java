package io.airlift.security.mtls;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import io.airlift.node.AddressToHostname;
import io.airlift.security.cert.CertificateBuilder;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.security.cert.CertificateBuilder.certificateBuilder;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.security.KeyStore.getDefaultType;
import static java.time.ZoneOffset.UTC;
import static java.time.temporal.ChronoUnit.DAYS;
import static java.util.Collections.list;
import static java.util.Locale.ROOT;
import static java.util.Objects.requireNonNull;
import static javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm;

/**
 * Automatic mutual TLS for an environment sharing a single secret.
 * <p>
 * A certificate authority (CA) key pair is derived deterministically from the shared secret, so
 * every node derives the same CA. Each node then generates its <em>own random</em> leaf key pair and
 * issues itself a leaf certificate signed by that CA. Peers trust each other with standard PKIX by
 * trusting the derived CA certificate as the only anchor: presenting a valid leaf requires a signature
 * from the CA, which requires knowledge of the shared secret.
 * <p>
 * This means the private key that terminates each TLS connection is unique per node and never
 * leaves it, and is not recoverable from the shared secret; only the ability to <em>mint</em> new
 * identities depends on the secret.
 */
public final class AutomaticMtls
{
    public static final int MIN_SHARED_SECRET_LENGTH = 32;

    private static final String CURVE_NAME = "secp256r1";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // The CA key pair must be byte-for-byte identical on every node, so the derivation parameters are
    // fixed constants (never configuration): two nodes deriving different CA keys could not trust each
    // other. The "v1" tag versions the Ed25519 seed derivation scheme; bump it if the algorithm changes.
    private static final String KDF_SALT_PREFIX = "airlift-automatic-mtls-v1:";
    private static final int KDF_ITERATIONS = 600_000; // OWASP 2023 floor for PBKDF2-HMAC-SHA256

    // The CA key pair is a pure, expensive (PBKDF2) function of (environment, sharedSecret). Memoize
    // it with bounded size and lifetime so repeated HTTP client and server setup calls (addClientTrust,
    // addCertificateAndKeyForCurrentNode) do not repeat the derivation while limiting credential
    // retention. Trust-only callers cache only the public CA certificate and never retain signing keys.
    private static final Cache<CacheKey, KeyPair> CA_KEY_PAIR_CACHE = CacheBuilder.newBuilder()
            .maximumSize(4)
            .expireAfterAccess(Duration.ofMinutes(5))
            .build();
    private static final Cache<CacheKey, X509Certificate> CA_CERTIFICATE_CACHE = CacheBuilder.newBuilder()
            .maximumSize(16)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    private AutomaticMtls() {}

    private record CacheKey(String environment, String sharedSecret) {}

    /**
     * Generates a random leaf key pair for the current node, issues it a CA-signed certificate that
     * includes the node's local addresses as subject alternative names, and stores the private key
     * with its {@code [leaf, CA]} chain in the key store. The derived CA certificate is also added as
     * a trusted entry so that a key store used directly as a trust store anchors peer verification.
     */
    @CanIgnoreReturnValue
    public static X509Certificate addCertificateAndKeyForCurrentNode(String sharedSecret, String environment, KeyStore keyStore, String keyStorePassword)
    {
        try {
            List<InetAddress> allLocalIpAddresses = getAllLocalIpAddresses();
            List<String> ipAddressMappedNames = allLocalIpAddresses.stream()
                    .map(AddressToHostname::encodeAddressAsHostname)
                    .collect(toImmutableList());
            return addNodeCertificateAndKey(sharedSecret, environment, keyStore, keyStorePassword, allLocalIpAddresses, ipAddressMappedNames);
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    @VisibleForTesting
    static X509Certificate addNodeCertificateAndKey(
            String sharedSecret,
            String environment,
            KeyStore keyStore,
            String keyStorePassword,
            List<InetAddress> ipSubjectAltNames,
            List<String> dnsSubjectAltNames)
    {
        try {
            KeyPair caKeyPair = caKeyPair(sharedSecret, environment);
            X509Certificate caCertificate = buildCaCertificate(caKeyPair, environment);
            CA_CERTIFICATE_CACHE.put(new CacheKey(environment, sharedSecret), caCertificate);

            KeyPair leafKeyPair = generateRandomEcKeyPair();
            X509Certificate leafCertificate = leafCertificateBuilder(environment)
                    .setKeyPair(leafKeyPair)
                    .addSanIpAddresses(ipSubjectAltNames)
                    .addSanDnsNames(dnsSubjectAltNames)
                    .buildIssuedBy(caKeyPair.getPrivate(), caCertificate);

            char[] password = keyStorePassword == null ? new char[0] : keyStorePassword.toCharArray();
            keyStore.setKeyEntry(environment, leafKeyPair.getPrivate(), password, new Certificate[] {leafCertificate, caCertificate});
            // Anchor for the case where this key store is used directly as a trust store.
            storeCaCertificate(keyStore, environment, caCertificate);
            return leafCertificate;
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Adds the derived CA certificate to the given (trust) store as a trust anchor, so that leaf
     * certificates issued by any node in the environment are trusted via standard PKIX validation.
     */
    public static void addClientTrust(String sharedSecret, KeyStore keyStore, String environment)
    {
        try {
            keyStore.setCertificateEntry(environment, caCertificate(sharedSecret, environment));
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Returns a standard PKIX trust manager anchored on the derived CA certificate.
     */
    public static X509TrustManager createTrustManager(String sharedSecret, String environment)
    {
        try {
            KeyStore trustStore = inMemoryKeyStore();
            trustStore.setCertificateEntry(environment, caCertificate(sharedSecret, environment));

            TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance("PKIX");
            trustManagerFactory.init(trustStore);
            return Arrays.stream(trustManagerFactory.getTrustManagers())
                    .filter(X509TrustManager.class::isInstance)
                    .map(X509TrustManager.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No X509TrustManager available"));
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Creates an {@link SSLContext} using the given key store and a PKIX trust manager anchored on
     * the derived CA certificate. A {@code null} {@code keyManagerPassword} is treated as an empty
     * password.
     */
    public static SSLContext createSSLContext(String sharedSecret, String environment, KeyStore keyStore, String keyManagerPassword)
    {
        try {
            KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(getDefaultAlgorithm());
            keyManagerFactory.init(keyStore, keyManagerPassword == null ? new char[0] : keyManagerPassword.toCharArray());

            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagerFactory.getKeyManagers(), new TrustManager[] {createTrustManager(sharedSecret, environment)}, null);
            return context;
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    @VisibleForTesting
    static X509Certificate caCertificate(String sharedSecret, String environment)
            throws GeneralSecurityException
    {
        validateSharedSecret(sharedSecret);
        CacheKey cacheKey = new CacheKey(environment, sharedSecret);
        try {
            return CA_CERTIFICATE_CACHE.get(cacheKey, () -> {
                KeyPair cachedKeyPair = CA_KEY_PAIR_CACHE.getIfPresent(cacheKey);
                KeyPair keyPair = cachedKeyPair != null ? cachedKeyPair : deriveCaKeyPair(sharedSecret, environment);
                return buildCaCertificate(keyPair, environment);
            });
        }
        catch (ExecutionException | UncheckedExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof GeneralSecurityException generalSecurityException) {
                throw generalSecurityException;
            }
            throwIfUnchecked(cause);
            throw new RuntimeException(cause);
        }
    }

    @VisibleForTesting
    static boolean isCaKeyPairCached(String sharedSecret, String environment)
    {
        return CA_KEY_PAIR_CACHE.getIfPresent(new CacheKey(environment, sharedSecret)) != null;
    }

    private static KeyPair caKeyPair(String sharedSecret, String environment)
    {
        validateSharedSecret(sharedSecret);
        try {
            return CA_KEY_PAIR_CACHE.get(
                    new CacheKey(environment, sharedSecret),
                    () -> deriveCaKeyPair(sharedSecret, environment));
        }
        catch (ExecutionException | UncheckedExecutionException e) {
            Throwable cause = e.getCause();
            throwIfUnchecked(cause);
            throw new RuntimeException(cause);
        }
    }

    private static void validateSharedSecret(String sharedSecret)
    {
        // Validate first so an invalid secret fails fast before the cache.
        requireNonNull(sharedSecret, "sharedSecret is null");
        checkArgument(sharedSecret.length() >= MIN_SHARED_SECRET_LENGTH,
                "automatic HTTPS shared secret must be at least %s characters; use a randomly generated high-entropy value",
                MIN_SHARED_SECRET_LENGTH);
        // HMAC-SHA256 zero-pads keys shorter than 64 bytes, so a trailing NUL would derive the same CA key.
        checkArgument(sharedSecret.indexOf('\0') < 0,
                "automatic HTTPS shared secret must not contain NUL characters");
    }

    private static X509Certificate buildCaCertificate(KeyPair caKeyPair, String environment)
            throws GeneralSecurityException
    {
        X500Principal caSubject = caSubject(environment);
        Instant notBefore = validityStart();
        return certificateBuilder()
                .setKeyPair(caKeyPair)
                .setSerialNumber(1)
                .setIssuer(caSubject)
                .setSubject(caSubject)
                .setNotBefore(notBefore)
                .setNotAfter(validityEnd(notBefore))
                .setCertificateAuthority(true)
                .buildSelfSigned();
    }

    private static CertificateBuilder leafCertificateBuilder(String environment)
    {
        Instant notBefore = validityStart();
        return certificateBuilder()
                .setSerialNumber(randomSerialNumber())
                .setSubject(new X500Principal("CN=" + environment))
                .setNotBefore(notBefore)
                .setNotAfter(validityEnd(notBefore));
    }

    // Random positive 63-bit serial so nodes issuing at the same moment do not collide.
    private static long randomSerialNumber()
    {
        long serial;
        do {
            serial = SECURE_RANDOM.nextLong() & Long.MAX_VALUE;
        }
        while (serial == 0);
        return serial;
    }

    private static Instant validityStart()
    {
        // Start a day early so peers with slight clock skew just after midnight UTC accept the certificate.
        return Instant.now().truncatedTo(DAYS).minus(1, DAYS);
    }

    private static Instant validityEnd(Instant start)
    {
        return start.atZone(UTC).plusYears(10).toInstant();
    }

    private static X500Principal caSubject(String environment)
    {
        return new X500Principal("CN=" + environment + ", OU=Airlift Automatic mTLS CA");
    }

    private static void storeCaCertificate(KeyStore keyStore, String environment, X509Certificate caCertificate)
            throws KeyStoreException
    {
        String baseAlias = "airlift-automatic-mtls-ca-" + environment;
        List<String> staleAliases = list(keyStore.aliases()).stream()
                .filter(alias -> isAutomaticCaAlias(alias, baseAlias))
                .filter(alias -> isMatchingCaCertificateEntry(keyStore, alias, caCertificate))
                .collect(toImmutableList());
        for (String staleAlias : staleAliases) {
            keyStore.deleteEntry(staleAlias);
        }

        String alias = baseAlias;
        for (int suffix = 1; keyStore.containsAlias(alias); suffix++) {
            alias = baseAlias + "-" + suffix;
        }
        keyStore.setCertificateEntry(alias, caCertificate);
    }

    private static boolean isAutomaticCaAlias(String alias, String baseAlias)
    {
        String normalizedAlias = alias.toLowerCase(ROOT);
        String normalizedBase = baseAlias.toLowerCase(ROOT);
        if (normalizedAlias.equals(normalizedBase)) {
            return true;
        }
        if (!normalizedAlias.startsWith(normalizedBase + "-")) {
            return false;
        }
        String suffix = normalizedAlias.substring(normalizedBase.length() + 1);
        return !suffix.isEmpty() && suffix.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean isMatchingCaCertificateEntry(KeyStore keyStore, String alias, X509Certificate caCertificate)
    {
        try {
            return keyStore.isCertificateEntry(alias)
                    && keyStore.getCertificate(alias) instanceof X509Certificate existing
                    && existing.getSubjectX500Principal().equals(caCertificate.getSubjectX500Principal());
        }
        catch (KeyStoreException e) {
            return false;
        }
    }

    private static KeyPair generateRandomEcKeyPair()
            throws GeneralSecurityException
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(CURVE_NAME));
        return generator.generateKeyPair();
    }

    private static List<InetAddress> getAllLocalIpAddresses()
            throws SocketException
    {
        ImmutableList.Builder<InetAddress> list = ImmutableList.builder();
        for (NetworkInterface networkInterface : list(NetworkInterface.getNetworkInterfaces())) {
            for (InetAddress address : list(networkInterface.getInetAddresses())) {
                if (!address.isAnyLocalAddress() && !address.isLinkLocalAddress() && !address.isMulticastAddress()) {
                    list.add(address);
                }
            }
        }
        return list.build();
    }

    /**
     * Deterministically derives the environment's CA key pair from the shared secret so that every
     * node derives the same CA. The secret is stretched through a salted, high-iteration KDF: a
     * captured certificate lets an attacker verify a guessed secret offline, so without stretching a
     * weak secret could be brute-forced cheaply. The salt is per environment so that work cannot be
     * amortized across environments. The output is an RFC 8032 Ed25519 private seed; SunEC performs
     * the public-key derivation, with runtime checks that reject changes to its seed handling or the
     * RFC 8032 section 7.1 test vector. No secret-dependent EC arithmetic is implemented here.
     */
    @VisibleForTesting
    static KeyPair deriveCaKeyPair(String sharedSecret, String environment)
    {
        try {
            byte[] salt = (KDF_SALT_PREFIX + environment).getBytes(UTF_8);
            char[] password = sharedSecret.toCharArray();
            PBEKeySpec keySpec = new PBEKeySpec(password, salt, KDF_ITERATIONS, 256);
            try {
                byte[] seed = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256", "SunJCE")
                        .generateSecret(keySpec)
                        .getEncoded();
                try {
                    return DeterministicEd25519.generateKeyPair(seed);
                }
                finally {
                    Arrays.fill(seed, (byte) 0);
                }
            }
            finally {
                keySpec.clearPassword();
                Arrays.fill(password, '\0');
            }
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    public static KeyStore inMemoryKeyStore()
    {
        try {
            KeyStore keyStore = KeyStore.getInstance(getDefaultType());
            keyStore.load(null, null);
            return keyStore;
        }
        catch (Exception e) {
            throw new RuntimeException("Failed to create in-memory keystore", e);
        }
    }
}
