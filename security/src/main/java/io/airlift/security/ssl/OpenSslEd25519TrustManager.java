package io.airlift.security.ssl;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * Netty's {@code ExtendedOpenSslSession.LOCAL_SUPPORTED_SIGNATURE_ALGORITHMS} omits {@code Ed25519},
 * causing JDK's {@code PKIXValidator} to reject Ed25519-signed certificates (such as Airlift
 * {@code AutomaticMtls} leaf certs) when verifying under {@code SslProvider.OPENSSL}. This wrapper
 * augments the handshake session's advertised local and peer signature algorithms with {@code Ed25519}
 * while preserving all JDK PKIX validation, algorithm constraints, and hostname verification.
 */
public final class OpenSslEd25519TrustManager
        extends X509ExtendedTrustManager
{
    private static volatile X509ExtendedTrustManager defaultTrustManager;

    private final X509ExtendedTrustManager delegate;

    private OpenSslEd25519TrustManager(X509ExtendedTrustManager delegate)
    {
        this.delegate = delegate;
    }

    public static X509ExtendedTrustManager wrap(TrustManagerFactory tmf)
    {
        if (tmf == null) {
            return null;
        }
        return wrapFromFactory(tmf);
    }

    public static X509ExtendedTrustManager wrapOrDefault(TrustManagerFactory tmf)
            throws GeneralSecurityException
    {
        if (tmf == null) {
            return getOrCreateDefaultTrustManager();
        }
        return wrapFromFactory(tmf);
    }

    private static X509ExtendedTrustManager getOrCreateDefaultTrustManager()
            throws GeneralSecurityException
    {
        X509ExtendedTrustManager cached = defaultTrustManager;
        if (cached != null) {
            return cached;
        }
        synchronized (OpenSslEd25519TrustManager.class) {
            cached = defaultTrustManager;
            if (cached == null) {
                TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                defaultTmf.init((KeyStore) null);
                cached = wrapFromFactory(defaultTmf);
                defaultTrustManager = cached;
            }
            return cached;
        }
    }

    private static X509ExtendedTrustManager wrapFromFactory(TrustManagerFactory tmf)
    {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509ExtendedTrustManager extended) {
                return new OpenSslEd25519TrustManager(extended);
            }
        }
        return null;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException
    {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException
    {
        delegate.checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException
    {
        delegate.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException
    {
        delegate.checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException
    {
        delegate.checkClientTrusted(chain, authType, OpenSslEd25519Engine.wrap(engine));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException
    {
        delegate.checkServerTrusted(chain, authType, OpenSslEd25519Engine.wrap(engine));
    }

    @Override
    public X509Certificate[] getAcceptedIssuers()
    {
        return delegate.getAcceptedIssuers();
    }
}
