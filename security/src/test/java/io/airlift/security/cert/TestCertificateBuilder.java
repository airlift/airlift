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

import org.bouncycastle.asn1.ASN1GeneralizedTime;
import org.bouncycastle.asn1.ASN1UTCTime;
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Certificate;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SignatureException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Date;

import static io.airlift.security.cert.CertificateBuilder.certificateBuilder;
import static java.time.ZoneOffset.UTC;
import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.YEARS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestCertificateBuilder
{
    @Test
    public void test()
            throws Exception
    {
        KeyPair keyPair = generateEcKeyPair();

        X500Principal issuer = new X500Principal("CN=issuer,O=Airlift");
        X500Principal subject = new X500Principal("CN=subject,O=Airlift");
        LocalDate notBefore = LocalDate.now(ZoneId.systemDefault());
        LocalDate notAfter = notBefore.plus(10, YEARS);
        X509Certificate certificate = certificateBuilder()
                .setKeyPair(keyPair)
                .setSerialNumber(12345)
                .setIssuer(issuer)
                .setNotBefore(notBefore)
                .setNotAfter(notAfter)
                .setSubject(subject)
                .buildSelfSigned();

        assertThat(certificate.getSerialNumber()).isEqualTo(BigInteger.valueOf(12345));
        assertThat(certificate.getIssuerX500Principal()).isEqualTo(issuer);
        assertThat(certificate.getNotBefore().toInstant()).isEqualTo(notBefore.atStartOfDay().toInstant(UTC));
        assertThat(certificate.getNotAfter().toInstant()).isEqualTo(notAfter.atTime(23, 59, 59).toInstant(UTC));
        assertThat(certificate.getSubjectX500Principal()).isEqualTo(subject);
        assertThat(certificate.getPublicKey()).isEqualTo(keyPair.getPublic());
        assertThat(certificate.getExtensionValue("2.5.29.17")).isNull();
        assertThat(certificate.getBasicConstraints()).isNotEqualTo(-1);
        assertThat(certificate.getKeyUsage()).isNull();

        X509Certificate selfSignedLeaf = newCertificateBuilder(keyPair, subject)
                .setIssuer(issuer)
                .setCertificateAuthority(false)
                .buildSelfSigned();
        assertThat(selfSignedLeaf.getBasicConstraints()).isEqualTo(-1);
        assertLeafKeyUsage(selfSignedLeaf);

        Certificate parsed = Certificate.getInstance(certificate.getEncoded());
        assertThat(parsed.getSignatureAlgorithm().getAlgorithm()).isEqualTo(X9ObjectIdentifiers.ecdsa_with_SHA256);
        assertThat(parsed.getSignatureAlgorithm().getParameters()).isNull();

        // verify certificate trusts itself
        verifyTrustedChain(certificate, new X509Certificate[] {certificate}, "EC");
    }

    @Test
    public void testEcLeafIssuedByEd25519Ca()
            throws Exception
    {
        KeyPair caKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        X500Principal caSubject = new X500Principal("CN=Ed25519 CA");
        X509Certificate caCertificate = newCertificateBuilder(caKeyPair, caSubject)
                .setIssuer(caSubject)
                .setCertificateAuthority(true)
                .buildSelfSigned();
        caCertificate.verify(caKeyPair.getPublic());
        assertThat(caCertificate.getExtensionValue("2.5.29.17")).isNull();
        assertThat(caCertificate.getBasicConstraints()).isNotEqualTo(-1);
        assertCaKeyUsage(caCertificate);

        KeyPair leafKeyPair = generateEcKeyPair();
        X509Certificate leafCertificate = newCertificateBuilder(leafKeyPair, new X500Principal("CN=leaf"))
                .setSerialNumber(2)
                .addSanDnsName("localhost")
                .buildIssuedBy(caKeyPair.getPrivate(), caCertificate);
        leafCertificate.verify(caKeyPair.getPublic());
        assertThat(leafCertificate.getIssuerX500Principal()).isEqualTo(caSubject);
        assertThat(leafCertificate.getPublicKey()).isEqualTo(leafKeyPair.getPublic());
        assertThat(leafCertificate.getBasicConstraints()).isEqualTo(-1);
        assertLeafKeyUsage(leafCertificate);

        Certificate ca = Certificate.getInstance(caCertificate.getEncoded());
        Certificate leaf = Certificate.getInstance(leafCertificate.getEncoded());
        for (Certificate certificate : new Certificate[] {ca, leaf}) {
            assertThat(certificate.getSignatureAlgorithm().getAlgorithm()).isEqualTo(EdECObjectIdentifiers.id_Ed25519);
            assertThat(certificate.getSignatureAlgorithm().getParameters()).isNull();
            assertThat(certificate.getTBSCertificate().getSignature()).isEqualTo(certificate.getSignatureAlgorithm());
        }
        assertAuthorityKeyIdentifierMatchesSubjectKeyIdentifier(ca, leaf);

        verifyTrustedChain(caCertificate, new X509Certificate[] {leafCertificate, caCertificate}, "ECDHE_ECDSA");
    }

    @Test
    public void testEcLeafIssuedByEcCa()
            throws Exception
    {
        KeyPair caKeyPair = generateEcKeyPair();
        X500Principal caSubject = new X500Principal("CN=EC CA");
        X509Certificate caCertificate = newCertificateBuilder(caKeyPair, caSubject)
                .setIssuer(caSubject)
                .setCertificateAuthority(true)
                .buildSelfSigned();
        caCertificate.verify(caKeyPair.getPublic());
        assertThat(caCertificate.getExtensionValue("2.5.29.17")).isNull();
        assertThat(caCertificate.getBasicConstraints()).isNotEqualTo(-1);
        assertCaKeyUsage(caCertificate);

        KeyPair leafKeyPair = generateEcKeyPair();
        X509Certificate leafCertificate = newCertificateBuilder(leafKeyPair, new X500Principal("CN=ec-leaf"))
                .setSerialNumber(2)
                .addSanDnsName("localhost")
                .buildIssuedBy(caKeyPair.getPrivate(), caCertificate);
        leafCertificate.verify(caKeyPair.getPublic());
        assertThat(leafCertificate.getIssuerX500Principal()).isEqualTo(caSubject);
        assertThat(leafCertificate.getPublicKey()).isEqualTo(leafKeyPair.getPublic());
        assertThat(leafCertificate.getBasicConstraints()).isEqualTo(-1);
        assertLeafKeyUsage(leafCertificate);

        Certificate ca = Certificate.getInstance(caCertificate.getEncoded());
        Certificate leaf = Certificate.getInstance(leafCertificate.getEncoded());
        for (Certificate certificate : new Certificate[] {ca, leaf}) {
            assertThat(certificate.getSignatureAlgorithm().getAlgorithm()).isEqualTo(X9ObjectIdentifiers.ecdsa_with_SHA256);
            assertThat(certificate.getSignatureAlgorithm().getParameters()).isNull();
            assertThat(certificate.getTBSCertificate().getSignature()).isEqualTo(certificate.getSignatureAlgorithm());
        }
        assertAuthorityKeyIdentifierMatchesSubjectKeyIdentifier(ca, leaf);

        verifyTrustedChain(caCertificate, new X509Certificate[] {leafCertificate, caCertificate}, "ECDHE_ECDSA");
    }

    @Test
    public void testIssuedByUsesExternalCaSubjectKeyIdentifier()
            throws Exception
    {
        KeyPair caKeyPair = generateEcKeyPair();
        X500Principal caSubject = new X500Principal("CN=External CA");
        Instant now = Instant.now().truncatedTo(DAYS);
        byte[] customSki = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};

        JcaX509v3CertificateBuilder bcBuilder = new JcaX509v3CertificateBuilder(
                caSubject,
                BigInteger.ONE,
                Date.from(now.minus(1, DAYS)),
                Date.from(now.plus(30, DAYS)),
                caSubject,
                caKeyPair.getPublic());
        bcBuilder.addExtension(Extension.subjectKeyIdentifier, false, new SubjectKeyIdentifier(customSki));
        bcBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA").build(caKeyPair.getPrivate());
        X509Certificate externalCa = new JcaX509CertificateConverter().getCertificate(bcBuilder.build(signer));

        KeyPair leafKeyPair = generateEcKeyPair();
        X509Certificate leafCertificate = newCertificateBuilder(leafKeyPair, new X500Principal("CN=leaf"))
                .setSerialNumber(2)
                .buildIssuedBy(caKeyPair.getPrivate(), externalCa);

        assertThat(leafCertificate.getIssuerX500Principal()).isEqualTo(caSubject);
        Certificate leaf = Certificate.getInstance(leafCertificate.getEncoded());
        byte[] leafAki = AuthorityKeyIdentifier.getInstance(leaf.getTBSCertificate().getExtensions()
                .getExtensionParsedValue(Extension.authorityKeyIdentifier)).getKeyIdentifierOctets();
        assertThat(leafAki).isEqualTo(customSki);
        verifyTrustedChain(externalCa, new X509Certificate[] {leafCertificate, externalCa}, "ECDHE_ECDSA");

        // Reject setting an explicit issuer when calling buildIssuedBy.
        assertThatThrownBy(() -> newCertificateBuilder(leafKeyPair, new X500Principal("CN=leaf"))
                .setIssuer(new X500Principal("CN=Other CA"))
                .buildIssuedBy(caKeyPair.getPrivate(), externalCa))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("issuer must not be set for buildIssuedBy");

        // Reject issuing with a CA private key that does not match the CA certificate.
        KeyPair wrongEcCaKeyPair = generateEcKeyPair();
        assertThatThrownBy(() -> newCertificateBuilder(leafKeyPair, new X500Principal("CN=leaf"))
                .buildIssuedBy(wrongEcCaKeyPair.getPrivate(), externalCa))
                .isInstanceOf(SignatureException.class);

        KeyPair wrongEd25519CaKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertThatThrownBy(() -> newCertificateBuilder(leafKeyPair, new X500Principal("CN=leaf"))
                .buildIssuedBy(wrongEd25519CaKeyPair.getPrivate(), externalCa))
                .isInstanceOf(GeneralSecurityException.class);

        // Reject buildSelfSigned() when public and private keys do not match.
        assertThatThrownBy(() -> newCertificateBuilder(new KeyPair(leafKeyPair.getPublic(), wrongEcCaKeyPair.getPrivate()), caSubject)
                .setIssuer(caSubject)
                .buildSelfSigned())
                .isInstanceOf(SignatureException.class);

        // Reject issuing from a non-CA (end-entity) certificate.
        assertThatThrownBy(() -> newCertificateBuilder(generateEcKeyPair(), new X500Principal("CN=child"))
                .buildIssuedBy(leafKeyPair.getPrivate(), leafCertificate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("caCertificate is not a certificate authority");

        // Reject issuing from a CA certificate whose KeyUsage omits keyCertSign.
        JcaX509v3CertificateBuilder noKeyCertSignBuilder = new JcaX509v3CertificateBuilder(
                caSubject,
                BigInteger.valueOf(3),
                Date.from(now.minus(1, DAYS)),
                Date.from(now.plus(30, DAYS)),
                caSubject,
                caKeyPair.getPublic());
        noKeyCertSignBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        noKeyCertSignBuilder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        X509Certificate caWithoutKeyCertSign = new JcaX509CertificateConverter().getCertificate(noKeyCertSignBuilder.build(signer));
        assertThatThrownBy(() -> newCertificateBuilder(generateEcKeyPair(), new X500Principal("CN=child"))
                .buildIssuedBy(caKeyPair.getPrivate(), caWithoutKeyCertSign))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("caCertificate KeyUsage does not allow keyCertSign");
    }

    @Test
    public void testValidityEncodingAcross2050Boundary()
            throws Exception
    {
        KeyPair keyPair = generateEcKeyPair();
        X500Principal subject = new X500Principal("CN=2050-boundary");
        Instant notBefore = Instant.parse("2049-12-31T00:00:00Z");
        Instant notAfter = Instant.parse("2050-01-01T00:00:00Z");

        X509Certificate certificate = certificateBuilder()
                .setKeyPair(keyPair)
                .setSerialNumber(1)
                .setIssuer(subject)
                .setSubject(subject)
                .setNotBefore(notBefore)
                .setNotAfter(notAfter)
                .buildSelfSigned();

        assertThat(certificate.getNotBefore().toInstant()).isEqualTo(notBefore);
        assertThat(certificate.getNotAfter().toInstant()).isEqualTo(notAfter);

        Certificate parsed = Certificate.getInstance(certificate.getEncoded());
        assertThat(parsed.getStartDate().toASN1Primitive()).isInstanceOf(ASN1UTCTime.class);
        assertThat(parsed.getEndDate().toASN1Primitive()).isInstanceOf(ASN1GeneralizedTime.class);
    }

    @Test
    public void testEmptySubjectMarksSubjectAltNameCritical()
            throws Exception
    {
        KeyPair caKeyPair = generateEcKeyPair();
        X500Principal caSubject = new X500Principal("CN=EC CA");
        X509Certificate caCertificate = newCertificateBuilder(caKeyPair, caSubject)
                .setIssuer(caSubject)
                .setCertificateAuthority(true)
                .buildSelfSigned();

        KeyPair leafKeyPair = generateEcKeyPair();
        X500Principal emptySubject = new X500Principal("");
        assertThatThrownBy(() -> newCertificateBuilder(leafKeyPair, emptySubject)
                .setSerialNumber(2)
                .buildIssuedBy(caKeyPair.getPrivate(), caCertificate))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("subject is empty and no subject alternative names are set");

        X509Certificate leaf = newCertificateBuilder(leafKeyPair, emptySubject)
                .setSerialNumber(2)
                .addSanDnsName("node.example.com")
                .buildIssuedBy(caKeyPair.getPrivate(), caCertificate);
        assertThat(leaf.getCriticalExtensionOIDs()).contains("2.5.29.17");
        assertThat(leaf.getSubjectAlternativeNames()).hasSize(1);
        verifyTrustedChain(caCertificate, new X509Certificate[] {leaf, caCertificate}, "ECDHE_ECDSA");

        // Named subject keeps SubjectAltName non-critical.
        X509Certificate namedLeaf = newCertificateBuilder(leafKeyPair, new X500Principal("CN=named"))
                .setSerialNumber(3)
                .addSanDnsName("node.example.com")
                .buildIssuedBy(caKeyPair.getPrivate(), caCertificate);
        assertThat(namedLeaf.getNonCriticalExtensionOIDs()).contains("2.5.29.17");
    }

    @Test
    public void testUnsupportedKeysRejected()
            throws Exception
    {
        KeyPairGenerator rsaGenerator = KeyPairGenerator.getInstance("RSA");
        rsaGenerator.initialize(2048);
        KeyPair rsaKeyPair = rsaGenerator.generateKeyPair();
        KeyPair ed448KeyPair = KeyPairGenerator.getInstance("Ed448").generateKeyPair();
        KeyPair ecKeyPair = generateEcKeyPair();

        X500Principal caSubject = new X500Principal("CN=EC CA");
        X509Certificate caCertificate = newCertificateBuilder(ecKeyPair, caSubject)
                .setIssuer(caSubject)
                .buildSelfSigned();

        for (KeyPair unsupported : new KeyPair[] {rsaKeyPair, ed448KeyPair}) {
            assertThatThrownBy(() -> certificateBuilder().setPublicKey(unsupported.getPublic()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not an EC or Ed25519 key");
            assertThatThrownBy(() -> certificateBuilder().setPrivateKey(unsupported.getPrivate()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not an EC or Ed25519 key");
            assertThatThrownBy(() -> certificateBuilder().setKeyPair(unsupported))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not an EC or Ed25519 key");
            assertThatThrownBy(() -> newCertificateBuilder(ecKeyPair, new X500Principal("CN=leaf"))
                    .buildIssuedBy(unsupported.getPrivate(), caCertificate))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not an EC or Ed25519 key");
        }

        // Rejected setKeyPair must not leave the builder partially mutated with the new public key.
        KeyPair otherEcKeyPair = generateEcKeyPair();
        CertificateBuilder builder = newCertificateBuilder(ecKeyPair, caSubject)
                .setIssuer(caSubject);
        assertThatThrownBy(() -> builder.setKeyPair(new KeyPair(otherEcKeyPair.getPublic(), rsaKeyPair.getPrivate())))
                .isInstanceOf(IllegalArgumentException.class);
        X509Certificate certificate = builder.buildSelfSigned();
        assertThat(certificate.getPublicKey()).isEqualTo(ecKeyPair.getPublic());
    }

    private static KeyPair generateEcKeyPair()
            throws Exception
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static CertificateBuilder newCertificateBuilder(KeyPair keyPair, X500Principal subject)
    {
        LocalDate today = LocalDate.now(UTC);
        return certificateBuilder()
                .setKeyPair(keyPair)
                .setSerialNumber(1)
                .setSubject(subject)
                .setNotBefore(today.minusDays(1))
                .setNotAfter(today.plusYears(1));
    }

    private static void assertCaKeyUsage(X509Certificate certificate)
    {
        assertThat(certificate.getKeyUsage())
                .containsExactly(false, false, false, false, false, true, true, false, false);
    }

    private static void assertLeafKeyUsage(X509Certificate certificate)
    {
        assertThat(certificate.getKeyUsage())
                .containsExactly(true, false, false, false, false, false, false, false, false);
    }

    private static void assertAuthorityKeyIdentifierMatchesSubjectKeyIdentifier(Certificate ca, Certificate leaf)
    {
        byte[] caKeyIdentifier = SubjectKeyIdentifier.getInstance(ca.getTBSCertificate().getExtensions()
                .getExtensionParsedValue(Extension.subjectKeyIdentifier)).getKeyIdentifier();
        byte[] leafAuthorityKeyIdentifier = AuthorityKeyIdentifier.getInstance(leaf.getTBSCertificate().getExtensions()
                .getExtensionParsedValue(Extension.authorityKeyIdentifier)).getKeyIdentifierOctets();
        assertThat(leafAuthorityKeyIdentifier).isEqualTo(caKeyIdentifier);
    }

    private static void verifyTrustedChain(X509Certificate anchor, X509Certificate[] chain, String authType)
            throws Exception
    {
        KeyStore trustStore = KeyStore.getInstance("JKS");
        trustStore.load(null, new char[0]);
        trustStore.setCertificateEntry("ca", anchor);
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(trustStore);

        X509TrustManager trustManager = Arrays.stream(trustManagerFactory.getTrustManagers())
                .filter(X509TrustManager.class::isInstance)
                .map(X509TrustManager.class::cast)
                .findFirst()
                .orElseThrow();
        trustManager.checkServerTrusted(chain, authType);
    }
}
