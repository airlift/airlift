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
package io.airlift.security.cert;

import javax.security.auth.x500.X500Principal;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.EdECKey;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static io.airlift.security.der.DerUtils.decodeOctetString;
import static io.airlift.security.der.DerUtils.encodeBitString;
import static io.airlift.security.der.DerUtils.encodeBooleanTrue;
import static io.airlift.security.der.DerUtils.encodeContextSpecificSequence;
import static io.airlift.security.der.DerUtils.encodeContextSpecificTag;
import static io.airlift.security.der.DerUtils.encodeGeneralizedTime;
import static io.airlift.security.der.DerUtils.encodeInteger;
import static io.airlift.security.der.DerUtils.encodeOctetString;
import static io.airlift.security.der.DerUtils.encodeOid;
import static io.airlift.security.der.DerUtils.encodeSequence;
import static io.airlift.security.der.DerUtils.encodeUtcTime;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.security.spec.NamedParameterSpec.ED25519;
import static java.time.ZoneOffset.UTC;
import static java.util.Objects.requireNonNull;

public class CertificateBuilder
{
    private static final String SUBJECT_KEY_IDENTIFIER_OID_STRING = "2.5.29.14";
    private static final byte[] SHA_256_WITH_ECDSA_ENCRYPTION_OID = encodeOid("1.2.840.10045.4.3.2");
    private static final byte[] ED25519_OID = encodeOid("1.3.101.112");
    private static final byte[] SUBJECT_KEY_IDENTIFIER_OID = encodeOid(SUBJECT_KEY_IDENTIFIER_OID_STRING);
    private static final byte[] KEY_USAGE_OID = encodeOid("2.5.29.15");
    private static final byte[] AUTHORITY_KEY_IDENTIFIER_OID = encodeOid("2.5.29.35");
    private static final byte[] BASIC_CONSTRAINTS_OID = encodeOid("2.5.29.19");
    private static final byte[] SUBJECT_ALT_NAME_OID = encodeOid("2.5.29.17");

    private PublicKey publicKey;
    private PrivateKey privateKey;

    private long serialNumber;
    private X500Principal issuer;
    private Instant notBefore;
    private Instant notAfter;
    private X500Principal subject;
    private Boolean certificateAuthority;
    private final List<String> sanDnsNames = new ArrayList<>();
    private final List<InetAddress> sanIpAddresses = new ArrayList<>();

    private CertificateBuilder() {}

    public static CertificateBuilder certificateBuilder()
    {
        return new CertificateBuilder();
    }

    public CertificateBuilder setKeyPair(KeyPair keyPair)
    {
        requireNonNull(keyPair, "keyPair is null");
        PublicKey publicKey = requireNonNull(keyPair.getPublic(), "publicKey is null");
        PrivateKey privateKey = requireNonNull(keyPair.getPrivate(), "privateKey is null");
        checkSupportedKey(publicKey);
        checkSupportedKey(privateKey);
        this.publicKey = publicKey;
        this.privateKey = privateKey;
        return this;
    }

    public CertificateBuilder setPublicKey(ECPublicKey publicKey)
    {
        return setPublicKey((PublicKey) publicKey);
    }

    public CertificateBuilder setPublicKey(PublicKey publicKey)
    {
        requireNonNull(publicKey, "publicKey is null");
        checkSupportedKey(publicKey);
        this.publicKey = publicKey;
        return this;
    }

    public CertificateBuilder setPrivateKey(ECPrivateKey privateKey)
    {
        return setPrivateKey((PrivateKey) privateKey);
    }

    public CertificateBuilder setPrivateKey(PrivateKey privateKey)
    {
        requireNonNull(privateKey, "privateKey is null");
        checkSupportedKey(privateKey);
        this.privateKey = privateKey;
        return this;
    }

    public CertificateBuilder setSerialNumber(long serialNumber)
    {
        checkArgument(serialNumber >= 0, "serialNumber is negative");
        this.serialNumber = serialNumber;
        return this;
    }

    public CertificateBuilder setIssuer(X500Principal issuer)
    {
        this.issuer = requireNonNull(issuer, "issuer is null");
        return this;
    }

    public CertificateBuilder setNotBefore(Instant notBefore)
    {
        this.notBefore = requireNonNull(notBefore, "notBefore is null");
        return this;
    }

    public CertificateBuilder setNotBefore(LocalDate notBefore)
    {
        requireNonNull(notBefore, "notBefore is null");
        this.notBefore = notBefore.atStartOfDay().toInstant(UTC);
        return this;
    }

    public CertificateBuilder setNotAfter(Instant notAfter)
    {
        this.notAfter = requireNonNull(notAfter, "notAfter is null");
        return this;
    }

    public CertificateBuilder setNotAfter(LocalDate notAfter)
    {
        requireNonNull(notAfter, "notAfter is null");
        this.notAfter = notAfter.atTime(23, 59, 59).toInstant(UTC);
        return this;
    }

    public CertificateBuilder setSubject(X500Principal subject)
    {
        this.subject = requireNonNull(subject, "subject is null");
        return this;
    }

    /**
     * Controls the basic constraints {@code cA} flag and key usage. Defaults to {@code true} for
     * {@link #buildSelfSigned()} (without emitting {@code KeyUsage} unless set explicitly) and
     * {@code false} for {@link #buildIssuedBy(PrivateKey, X509Certificate)}.
     */
    public CertificateBuilder setCertificateAuthority(boolean certificateAuthority)
    {
        this.certificateAuthority = certificateAuthority;
        return this;
    }

    public CertificateBuilder addSanIpAddress(InetAddress address)
    {
        this.sanIpAddresses.add(requireNonNull(address, "address is null"));
        return this;
    }

    public CertificateBuilder addSanIpAddresses(List<InetAddress> addresses)
    {
        requireNonNull(addresses, "addresses is null");
        addresses.forEach(this::addSanIpAddress);
        return this;
    }

    public CertificateBuilder addSanDnsName(String dnsName)
    {
        this.sanDnsNames.add(requireNonNull(dnsName, "dnsName is null"));
        return this;
    }

    public CertificateBuilder addSanDnsNames(List<String> dnsNames)
    {
        requireNonNull(dnsNames, "dnsNames is null");
        dnsNames.forEach(this::addSanDnsName);
        return this;
    }

    public X509Certificate buildSelfSigned()
            throws GeneralSecurityException
    {
        checkState(privateKey != null, "privateKey is not set");
        checkState(publicKey != null, "publicKey is not set");
        checkState(issuer != null, "issuer is not set");
        boolean isCertificateAuthority = certificateAuthority != null ? certificateAuthority : true;
        boolean emitKeyUsage = certificateAuthority != null;
        X509Certificate certificate = build(privateKey, issuer, hashPublicKey(publicKey), isCertificateAuthority, emitKeyUsage);
        certificate.verify(publicKey);
        return certificate;
    }

    /**
     * Builds a certificate signed by the given issuing (CA) certificate and private key rather than
     * self-signed. The issuer name is taken from {@code caCertificate}'s subject, and the authority
     * key identifier is taken from {@code caCertificate}'s subject key identifier (or derived from
     * its public key if absent).
     */
    public X509Certificate buildIssuedBy(PrivateKey caPrivateKey, X509Certificate caCertificate)
            throws GeneralSecurityException
    {
        requireNonNull(caPrivateKey, "caPrivateKey is null");
        requireNonNull(caCertificate, "caCertificate is null");
        checkState(issuer == null, "issuer must not be set for buildIssuedBy");
        checkArgument(caCertificate.getBasicConstraints() != -1, "caCertificate is not a certificate authority");
        boolean[] caKeyUsage = caCertificate.getKeyUsage();
        checkArgument(caKeyUsage == null || (caKeyUsage.length > 5 && caKeyUsage[5]), "caCertificate KeyUsage does not allow keyCertSign");
        boolean isCertificateAuthority = certificateAuthority != null ? certificateAuthority : false;
        X509Certificate certificate = build(caPrivateKey, caCertificate.getSubjectX500Principal(), authorityKeyIdentifier(caCertificate), isCertificateAuthority, true);
        certificate.verify(caCertificate.getPublicKey());
        return certificate;
    }

    private X509Certificate build(PrivateKey signingKey, X500Principal effectiveIssuer, byte[] authorityKeyHash, boolean isCertificateAuthority, boolean emitKeyUsage)
            throws GeneralSecurityException
    {
        checkSupportedKey(signingKey);
        checkState(publicKey != null, "publicKey is not set");
        checkState(notBefore != null, "notBefore is not set");
        checkState(notAfter != null, "notAfter is not set");
        checkState(!notBefore.isAfter(notAfter), "notAfter is before notBefore");
        checkState(subject != null, "subject is not set");

        byte[] subjectKeyHash = hashPublicKey(publicKey);
        boolean ed25519 = isEd25519(signingKey);
        String signatureAlgorithm = ed25519 ? ED25519.getName() : "SHA256withECDSA";
        // RFC 8410 (Ed25519) and RFC 5758 (ECDSA) require absent algorithm parameters.
        byte[] signatureAlgorithmIdentifier = ed25519
                ? encodeSequence(ED25519_OID)
                : encodeSequence(SHA_256_WITH_ECDSA_ENCRYPTION_OID);

        List<byte[]> sans = new ArrayList<>();
        sanDnsNames.stream()
                .map(address -> encodeContextSpecificTag(2, address.getBytes(UTF_8)))
                .forEach(sans::add);
        sanIpAddresses.stream()
                .map(InetAddress::getAddress)
                .map(address -> encodeContextSpecificTag(7, address))
                .forEach(sans::add);
        boolean emptySubject = subject.getName().isEmpty();
        checkState(!emptySubject || !sans.isEmpty(), "subject is empty and no subject alternative names are set");

        // BasicConstraints value: for a CA, SEQUENCE { cA TRUE }; for a leaf, the empty SEQUENCE
        // (cA defaults to FALSE).
        byte[] basicConstraintsValue = isCertificateAuthority
                ? encodeSequence(encodeBooleanTrue())
                : encodeSequence();

        List<byte[]> extensions = new ArrayList<>();
        extensions.add(encodeSequence(
                SUBJECT_KEY_IDENTIFIER_OID,
                encodeOctetString(encodeOctetString(subjectKeyHash))));
        extensions.add(encodeSequence(
                AUTHORITY_KEY_IDENTIFIER_OID,
                encodeOctetString(encodeSequence(encodeContextSpecificTag(0, authorityKeyHash)))));
        extensions.add(encodeSequence(
                BASIC_CONSTRAINTS_OID,
                encodeBooleanTrue(),
                encodeOctetString(basicConstraintsValue)));
        if (emitKeyUsage) {
            // KeyUsage BIT STRING: CA gets keyCertSign (bit 5) + cRLSign (bit 6); leaf gets digitalSignature (bit 0).
            byte[] keyUsageValue = isCertificateAuthority
                    ? encodeBitString(1, new byte[] {0x06})
                    : encodeBitString(7, new byte[] {(byte) 0x80});
            extensions.add(encodeSequence(
                    KEY_USAGE_OID,
                    encodeBooleanTrue(),
                    encodeOctetString(keyUsageValue)));
        }
        // Only emit SubjectAltName when there is at least one name: an empty GeneralNames SEQUENCE
        // is invalid per RFC 5280, and the JDK can't read it back. RFC 5280 section 4.1.2.6 requires
        // SubjectAltName to be critical when the subject name is empty.
        if (!sans.isEmpty()) {
            byte[] encodedSans = encodeOctetString(encodeSequence(sans.toArray(new byte[0][])));
            extensions.add(emptySubject
                    ? encodeSequence(SUBJECT_ALT_NAME_OID, encodeBooleanTrue(), encodedSans)
                    : encodeSequence(SUBJECT_ALT_NAME_OID, encodedSans));
        }

        byte[] rawCertificate = encodeSequence(
                // version: 2
                encodeContextSpecificSequence(0, encodeInteger(2)),
                // serialNumber
                encodeInteger(serialNumber),
                // signature kind
                signatureAlgorithmIdentifier,
                // issuer
                effectiveIssuer.getEncoded(),
                // validity
                encodeSequence(
                        // not before
                        encodeValidityTime(notBefore),
                        // not after
                        encodeValidityTime(notAfter)),
                // subject
                subject.getEncoded(),
                // public key
                publicKey.getEncoded(),
                // extensions
                encodeContextSpecificSequence(3, encodeSequence(extensions.toArray(new byte[0][]))));

        byte[] signature = signCertificate(signingKey, signatureAlgorithm, rawCertificate);

        byte[] encodedCertificate = encodeSequence(
                rawCertificate,
                // signature kind
                signatureAlgorithmIdentifier,
                // signature
                encodeBitString(0, signature));

        CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) certificateFactory.generateCertificate(new ByteArrayInputStream(encodedCertificate));
    }

    private static byte[] encodeValidityTime(Instant instant)
    {
        int year = instant.atZone(UTC).getYear();
        // RFC 5280 section 4.1.2.5: UTCTime through 2049, GeneralizedTime for 2050 and later.
        if (year >= 1950 && year <= 2049) {
            return encodeUtcTime(instant);
        }
        return encodeGeneralizedTime(instant);
    }

    private static byte[] authorityKeyIdentifier(X509Certificate caCertificate)
            throws NoSuchAlgorithmException
    {
        byte[] extensionValue = caCertificate.getExtensionValue(SUBJECT_KEY_IDENTIFIER_OID_STRING);
        if (extensionValue != null) {
            return decodeOctetString(decodeOctetString(extensionValue));
        }
        return hashPublicKey(caCertificate.getPublicKey());
    }

    private static byte[] signCertificate(PrivateKey signingKey, String algorithm, byte[] rawCertificate)
            throws GeneralSecurityException
    {
        Signature signature = Signature.getInstance(algorithm);
        signature.initSign(signingKey);
        signature.update(rawCertificate);
        return signature.sign();
    }

    private static byte[] hashPublicKey(PublicKey publicKey)
            throws NoSuchAlgorithmException
    {
        // EC: the DER sequence of the affine coordinates; Ed25519: the encoded public key.
        byte[] rawKey;
        if (publicKey instanceof ECPublicKey ecPublicKey) {
            rawKey = encodeSequence(
                    encodeInteger(ecPublicKey.getW().getAffineX()),
                    encodeInteger(ecPublicKey.getW().getAffineY()));
        }
        else {
            rawKey = publicKey.getEncoded();
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        return digest.digest(rawKey);
    }

    private static void checkSupportedKey(Key key)
    {
        checkArgument(key instanceof ECKey || isEd25519(key), "not an EC or Ed25519 key: %s", key.getAlgorithm());
    }

    private static boolean isEd25519(Key key)
    {
        return key instanceof EdECKey edKey && edKey.getParams() != null && edKey.getParams().getName().equals(ED25519.getName());
    }
}
