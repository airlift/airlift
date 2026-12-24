package io.airlift.security.ssl;

import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLKeyException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.X509ExtendedKeyManager;

import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestOpenSslEd25519KeyManager
{
    @Test
    void testAugmentsLocalAndPeerSignatureAlgorithms()
    {
        assertSessionAlgorithms(new String[] {"SHA256withECDSA"},
                new String[] {"SHA256withRSA"},
                new String[] {"SHA256withECDSA", "Ed25519"},
                new String[] {"SHA256withRSA", "Ed25519"});
    }

    @Test
    void testHandlesNullAndEmptyPeerSignatureAlgorithms()
    {
        assertSessionAlgorithms(null, null, new String[] {"Ed25519"}, new String[] {"Ed25519"});
        assertSessionAlgorithms(new String[] {"SHA256withECDSA"},
                new String[0],
                new String[] {"SHA256withECDSA", "Ed25519"},
                new String[] {"SHA256withECDSA", "Ed25519"});
    }

    @Test
    void testDoesNotDuplicateEd25519()
    {
        assertSessionAlgorithms(
                new String[] {"SHA256withECDSA", "Ed25519"},
                new String[] {"SHA256withRSA", "Ed25519"},
                new String[] {"SHA256withECDSA", "Ed25519"},
                new String[] {"SHA256withRSA", "Ed25519"});
    }

    @Test
    void testTlsCipherSuitesExpandAndFilter()
    {
        List<String> available = List.of("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
        assertThat(TlsCipherSuites.anyIncludeMatchesNone(available, List.of("TLS_AES_.*"))).isFalse();
        assertThat(TlsCipherSuites.anyIncludeMatchesNone(available, List.of("TLS_DHE_.*"))).isTrue();
        assertThat(TlsCipherSuites.expandAndFilter(available, List.of("TLS_AES_.*"), List.of(".*384.*"), null, "TEST"))
                .containsExactly("TLS_AES_128_GCM_SHA256");
        assertThat(TlsCipherSuites.expandAndFilter(available, List.of(), List.of(".*RSA.*"), "TLS_AES_128_GCM_SHA256", "TEST"))
                .containsExactly("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384");
        assertThatThrownBy(() -> TlsCipherSuites.expandAndFilter(available, List.of("TLS_AES_.*"), List.of(".*"), null, "TEST"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No supported TLS cipher suites remain");
    }

    private static void assertSessionAlgorithms(String[] local, String[] peer, String[] expectedLocal, String[] expectedPeer)
    {
        ExtendedSSLSession baseSession = new StubExtendedSession(local, peer);
        SSLEngine baseEngine = new StubSSLEngine(baseSession);
        AtomicReference<ExtendedSSLSession> observed = new AtomicReference<>();

        X509ExtendedKeyManager delegate = new StubKeyManager(observed);
        X509ExtendedKeyManager wrapped = OpenSslEd25519KeyManager.wrap(delegate);

        assertThat(wrapped.chooseEngineServerAlias("EC", null, baseEngine)).isEqualTo("server-alias");
        assertThat(observed.get().getLocalSupportedSignatureAlgorithms()).containsExactly(expectedLocal);
        assertThat(observed.get().getPeerSupportedSignatureAlgorithms()).containsExactly(expectedPeer);

        observed.set(null);
        assertThat(wrapped.chooseEngineClientAlias(new String[] {"EC"}, null, baseEngine)).isEqualTo("client-alias");
        assertThat(observed.get().getLocalSupportedSignatureAlgorithms()).containsExactly(expectedLocal);
        assertThat(observed.get().getPeerSupportedSignatureAlgorithms()).containsExactly(expectedPeer);
    }

    private static final class StubKeyManager
            extends X509ExtendedKeyManager
    {
        private final AtomicReference<ExtendedSSLSession> observed;

        private StubKeyManager(AtomicReference<ExtendedSSLSession> observed)
        {
            this.observed = observed;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine)
        {
            observed.set((ExtendedSSLSession) engine.getHandshakeSession());
            return "client-alias";
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine)
        {
            observed.set((ExtendedSSLSession) engine.getHandshakeSession());
            return "server-alias";
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers)
        {
            return new String[0];
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket)
        {
            return null;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers)
        {
            return new String[0];
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket)
        {
            return null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias)
        {
            return new X509Certificate[0];
        }

        @Override
        public PrivateKey getPrivateKey(String alias)
        {
            return null;
        }
    }

    private static final class StubSSLEngine
            extends SSLEngine
    {
        private final SSLSession handshakeSession;

        private StubSSLEngine(SSLSession handshakeSession)
        {
            this.handshakeSession = handshakeSession;
        }

        @Override
        public SSLSession getHandshakeSession()
        {
            return handshakeSession;
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Runnable getDelegatedTask()
        {
            return null;
        }

        @Override
        public void closeInbound() {}

        @Override
        public boolean isInboundDone()
        {
            return false;
        }

        @Override
        public void closeOutbound() {}

        @Override
        public boolean isOutboundDone()
        {
            return false;
        }

        @Override
        public String[] getSupportedCipherSuites()
        {
            return new String[0];
        }

        @Override
        public String[] getEnabledCipherSuites()
        {
            return new String[0];
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {}

        @Override
        public String[] getSupportedProtocols()
        {
            return new String[0];
        }

        @Override
        public String[] getEnabledProtocols()
        {
            return new String[0];
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {}

        @Override
        public SSLSession getSession()
        {
            return handshakeSession;
        }

        @Override
        public void beginHandshake() {}

        @Override
        public SSLEngineResult.HandshakeStatus getHandshakeStatus()
        {
            return SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
        }

        @Override
        public void setUseClientMode(boolean mode) {}

        @Override
        public boolean getUseClientMode()
        {
            return false;
        }

        @Override
        public void setNeedClientAuth(boolean need) {}

        @Override
        public boolean getNeedClientAuth()
        {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {}

        @Override
        public boolean getWantClientAuth()
        {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {}

        @Override
        public boolean getEnableSessionCreation()
        {
            return false;
        }
    }

    private static final class StubExtendedSession
            extends ExtendedSSLSession
    {
        private final String[] local;
        private final String[] peer;

        private StubExtendedSession(String[] local, String[] peer)
        {
            this.local = local;
            this.peer = peer;
        }

        @Override
        public String[] getLocalSupportedSignatureAlgorithms()
        {
            return local;
        }

        @Override
        public String[] getPeerSupportedSignatureAlgorithms()
        {
            return peer;
        }

        @Override
        public List<SNIServerName> getRequestedServerNames()
        {
            return List.of();
        }

        @Override
        public byte[] getId()
        {
            return new byte[0];
        }

        @Override
        public SSLSessionContext getSessionContext()
        {
            return null;
        }

        @Override
        public long getCreationTime()
        {
            return 0;
        }

        @Override
        public long getLastAccessedTime()
        {
            return 0;
        }

        @Override
        public void invalidate() {}

        @Override
        public boolean isValid()
        {
            return true;
        }

        @Override
        public void putValue(String name, Object value) {}

        @Override
        public Object getValue(String name)
        {
            return null;
        }

        @Override
        public void removeValue(String name) {}

        @Override
        public String[] getValueNames()
        {
            return new String[0];
        }

        @Override
        public Certificate[] getPeerCertificates()
                throws SSLPeerUnverifiedException
        {
            return new Certificate[0];
        }

        @Override
        public Certificate[] getLocalCertificates()
        {
            return new Certificate[0];
        }

        @Override
        public Principal getPeerPrincipal()
                throws SSLPeerUnverifiedException
        {
            return null;
        }

        @Override
        public Principal getLocalPrincipal()
        {
            return null;
        }

        @Override
        public String getCipherSuite()
        {
            return null;
        }

        @Override
        public String getProtocol()
        {
            return "TLSv1.3";
        }

        @Override
        public String getPeerHost()
        {
            return "localhost";
        }

        @Override
        public int getPeerPort()
        {
            return 443;
        }

        @Override
        public int getPacketBufferSize()
        {
            return 0;
        }

        @Override
        public int getApplicationBufferSize()
        {
            return 0;
        }

        @Override
        public SecretKey exportKeyingMaterialKey(String keyAlg, String label, byte[] context, int length)
                throws SSLKeyException
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] exportKeyingMaterialData(String label, byte[] context, int length)
                throws SSLKeyException
        {
            throw new UnsupportedOperationException();
        }
    }
}
