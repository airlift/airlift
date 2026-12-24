package io.airlift.security.ssl;

import javax.crypto.SecretKey;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLKeyException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;

import java.nio.ByteBuffer;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;

final class OpenSslEd25519Engine
{
    private static final String ED25519 = "Ed25519";

    private OpenSslEd25519Engine() {}

    static SSLEngine wrap(SSLEngine engine)
    {
        if (engine == null) {
            return null;
        }
        return new Ed25519SSLEngine(engine);
    }

    static SSLSession wrapSession(SSLSession session)
    {
        if (session instanceof ExtendedSSLSession extended) {
            return new Ed25519ExtendedSSLSession(extended);
        }
        return session;
    }

    static String[] addEd25519(String[] algorithms)
    {
        if (algorithms == null) {
            return new String[] {ED25519};
        }
        for (String algorithm : algorithms) {
            if (ED25519.equals(algorithm)) {
                return algorithms;
            }
        }
        String[] extended = Arrays.copyOf(algorithms, algorithms.length + 1);
        extended[algorithms.length] = ED25519;
        return extended;
    }

    private static final class Ed25519SSLEngine
            extends SSLEngine
    {
        private final SSLEngine delegate;

        private Ed25519SSLEngine(SSLEngine delegate)
        {
            super(delegate.getPeerHost(), delegate.getPeerPort());
            this.delegate = delegate;
        }

        @Override
        public String getPeerHost()
        {
            return delegate.getPeerHost();
        }

        @Override
        public int getPeerPort()
        {
            return delegate.getPeerPort();
        }

        @Override
        public SSLSession getSession()
        {
            return wrapSession(delegate.getSession());
        }

        @Override
        public SSLSession getHandshakeSession()
        {
            return wrapSession(delegate.getHandshakeSession());
        }

        @Override
        public SSLParameters getSSLParameters()
        {
            return delegate.getSSLParameters();
        }

        @Override
        public void setSSLParameters(SSLParameters params)
        {
            delegate.setSSLParameters(params);
        }

        @Override
        public String getApplicationProtocol()
        {
            return delegate.getApplicationProtocol();
        }

        @Override
        public String getHandshakeApplicationProtocol()
        {
            return delegate.getHandshakeApplicationProtocol();
        }

        @Override
        public void setHandshakeApplicationProtocolSelector(BiFunction<SSLEngine, List<String>, String> selector)
        {
            delegate.setHandshakeApplicationProtocolSelector(selector);
        }

        @Override
        public BiFunction<SSLEngine, List<String>, String> getHandshakeApplicationProtocolSelector()
        {
            return delegate.getHandshakeApplicationProtocolSelector();
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst)
                throws SSLException
        {
            return delegate.wrap(srcs, offset, length, dst);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length)
                throws SSLException
        {
            return delegate.unwrap(src, dsts, offset, length);
        }

        @Override
        public Runnable getDelegatedTask()
        {
            return delegate.getDelegatedTask();
        }

        @Override
        public void closeInbound()
                throws SSLException
        {
            delegate.closeInbound();
        }

        @Override
        public boolean isInboundDone()
        {
            return delegate.isInboundDone();
        }

        @Override
        public void closeOutbound()
        {
            delegate.closeOutbound();
        }

        @Override
        public boolean isOutboundDone()
        {
            return delegate.isOutboundDone();
        }

        @Override
        public String[] getSupportedCipherSuites()
        {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public String[] getEnabledCipherSuites()
        {
            return delegate.getEnabledCipherSuites();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites)
        {
            delegate.setEnabledCipherSuites(suites);
        }

        @Override
        public String[] getSupportedProtocols()
        {
            return delegate.getSupportedProtocols();
        }

        @Override
        public String[] getEnabledProtocols()
        {
            return delegate.getEnabledProtocols();
        }

        @Override
        public void setEnabledProtocols(String[] protocols)
        {
            delegate.setEnabledProtocols(protocols);
        }

        @Override
        public void beginHandshake()
                throws SSLException
        {
            delegate.beginHandshake();
        }

        @Override
        public SSLEngineResult.HandshakeStatus getHandshakeStatus()
        {
            return delegate.getHandshakeStatus();
        }

        @Override
        public void setUseClientMode(boolean mode)
        {
            delegate.setUseClientMode(mode);
        }

        @Override
        public boolean getUseClientMode()
        {
            return delegate.getUseClientMode();
        }

        @Override
        public void setNeedClientAuth(boolean need)
        {
            delegate.setNeedClientAuth(need);
        }

        @Override
        public boolean getNeedClientAuth()
        {
            return delegate.getNeedClientAuth();
        }

        @Override
        public void setWantClientAuth(boolean want)
        {
            delegate.setWantClientAuth(want);
        }

        @Override
        public boolean getWantClientAuth()
        {
            return delegate.getWantClientAuth();
        }

        @Override
        public void setEnableSessionCreation(boolean flag)
        {
            delegate.setEnableSessionCreation(flag);
        }

        @Override
        public boolean getEnableSessionCreation()
        {
            return delegate.getEnableSessionCreation();
        }
    }

    private static final class Ed25519ExtendedSSLSession
            extends ExtendedSSLSession
    {
        private final ExtendedSSLSession delegate;

        private Ed25519ExtendedSSLSession(ExtendedSSLSession delegate)
        {
            this.delegate = delegate;
        }

        @Override
        public String[] getLocalSupportedSignatureAlgorithms()
        {
            return addEd25519(delegate.getLocalSupportedSignatureAlgorithms());
        }

        @Override
        public String[] getPeerSupportedSignatureAlgorithms()
        {
            String[] peer = delegate.getPeerSupportedSignatureAlgorithms();
            if (peer == null || peer.length == 0) {
                return getLocalSupportedSignatureAlgorithms();
            }
            return addEd25519(peer);
        }

        @Override
        public List<SNIServerName> getRequestedServerNames()
        {
            return delegate.getRequestedServerNames();
        }

        @Override
        public List<byte[]> getStatusResponses()
        {
            return delegate.getStatusResponses();
        }

        @Override
        public SecretKey exportKeyingMaterialKey(String keyAlg, String label, byte[] context, int length)
                throws SSLKeyException
        {
            return delegate.exportKeyingMaterialKey(keyAlg, label, context, length);
        }

        @Override
        public byte[] exportKeyingMaterialData(String label, byte[] context, int length)
                throws SSLKeyException
        {
            return delegate.exportKeyingMaterialData(label, context, length);
        }

        @Override
        public byte[] getId()
        {
            return delegate.getId();
        }

        @Override
        public SSLSessionContext getSessionContext()
        {
            return delegate.getSessionContext();
        }

        @Override
        public long getCreationTime()
        {
            return delegate.getCreationTime();
        }

        @Override
        public long getLastAccessedTime()
        {
            return delegate.getLastAccessedTime();
        }

        @Override
        public void invalidate()
        {
            delegate.invalidate();
        }

        @Override
        public boolean isValid()
        {
            return delegate.isValid();
        }

        @Override
        public void putValue(String name, Object value)
        {
            delegate.putValue(name, value);
        }

        @Override
        public Object getValue(String name)
        {
            return delegate.getValue(name);
        }

        @Override
        public void removeValue(String name)
        {
            delegate.removeValue(name);
        }

        @Override
        public String[] getValueNames()
        {
            return delegate.getValueNames();
        }

        @Override
        public Certificate[] getPeerCertificates()
                throws SSLPeerUnverifiedException
        {
            return delegate.getPeerCertificates();
        }

        @Override
        public Certificate[] getLocalCertificates()
        {
            return delegate.getLocalCertificates();
        }

        @Override
        public Principal getPeerPrincipal()
                throws SSLPeerUnverifiedException
        {
            return delegate.getPeerPrincipal();
        }

        @Override
        public Principal getLocalPrincipal()
        {
            return delegate.getLocalPrincipal();
        }

        @Override
        public String getCipherSuite()
        {
            return delegate.getCipherSuite();
        }

        @Override
        public String getProtocol()
        {
            return delegate.getProtocol();
        }

        @Override
        public String getPeerHost()
        {
            return delegate.getPeerHost();
        }

        @Override
        public int getPeerPort()
        {
            return delegate.getPeerPort();
        }

        @Override
        public int getPacketBufferSize()
        {
            return delegate.getPacketBufferSize();
        }

        @Override
        public int getApplicationBufferSize()
        {
            return delegate.getApplicationBufferSize();
        }
    }
}
