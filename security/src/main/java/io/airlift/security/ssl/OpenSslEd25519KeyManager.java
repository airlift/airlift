package io.airlift.security.ssl;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

import static java.util.Objects.requireNonNull;

/**
 * Augments the OpenSSL handshake session's advertised local and peer signature algorithms with
 * {@code Ed25519} when selecting key material. In JDK 26 (JDK-8359956), {@code SunX509KeyManagerImpl}
 * validates certificate chain signature algorithms against {@code getPeerSupportedSignatureAlgorithms()},
 * which omits {@code Ed25519} for BoringSSL peers and causes {@code AutomaticMtls} leaf certificates
 * (ECDSA signed by an Ed25519 CA) to be rejected with "Unable to find key material".
 */
public final class OpenSslEd25519KeyManager
        extends X509ExtendedKeyManager
{
    private final X509ExtendedKeyManager delegate;

    private OpenSslEd25519KeyManager(X509ExtendedKeyManager delegate)
    {
        this.delegate = requireNonNull(delegate, "delegate is null");
    }

    public static X509ExtendedKeyManager wrap(KeyManagerFactory keyManagerFactory)
    {
        if (keyManagerFactory == null) {
            return null;
        }
        for (KeyManager keyManager : keyManagerFactory.getKeyManagers()) {
            if (keyManager instanceof X509ExtendedKeyManager extended) {
                return new OpenSslEd25519KeyManager(extended);
            }
        }
        return null;
    }

    public static X509ExtendedKeyManager wrap(X509ExtendedKeyManager delegate)
    {
        if (delegate == null) {
            return null;
        }
        return new OpenSslEd25519KeyManager(delegate);
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers)
    {
        return delegate.getClientAliases(keyType, issuers);
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket)
    {
        return delegate.chooseClientAlias(keyType, issuers, socket);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers)
    {
        return delegate.getServerAliases(keyType, issuers);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket)
    {
        return delegate.chooseServerAlias(keyType, issuers, socket);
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

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine)
    {
        return delegate.chooseEngineClientAlias(keyType, issuers, OpenSslEd25519Engine.wrap(engine));
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine)
    {
        return delegate.chooseEngineServerAlias(keyType, issuers, OpenSslEd25519Engine.wrap(engine));
    }
}
