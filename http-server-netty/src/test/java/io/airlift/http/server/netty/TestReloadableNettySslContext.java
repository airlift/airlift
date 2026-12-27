package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpsConfig;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslHandler;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLEngine;
import javax.security.auth.x500.X500Principal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestReloadableNettySslContext
{
    private static final String TEST_SHARED_SECRET = "0123456789abcdef0123456789abcdef-test-secret";

    @Test
    public void testExtractCnHandlesRfc2253EscapedComma()
    {
        X500Principal principal = new X500Principal("CN=foo\\,bar,O=Example,C=US");
        assertThat(ReloadableNettySslContext.extractCn(principal)).isEqualTo("foo,bar");
    }

    @Test
    public void testRegexIncludeAndExcludeCipherSuites()
    {
        HttpsConfig config = new HttpsConfig()
                .setAutomaticHttpsSharedSecret(TEST_SHARED_SECRET)
                .setHttpsIncludedCipherSuites("TLS_AES_.*GCM_.*")
                .setHttpsExcludedCipherSuites(".*384.*");

        ReloadableNettySslContext context = new ReloadableNettySslContext(config, "test", ClientCertificate.NONE, null);
        SslHandler handler = (SslHandler) context.newSslHandler(ByteBufAllocator.DEFAULT);
        try {
            SSLEngine engine = handler.engine();
            assertThat(engine.getEnabledCipherSuites())
                    .contains("TLS_AES_128_GCM_SHA256")
                    .doesNotContain("TLS_AES_256_GCM_SHA384");
        }
        finally {
            handler.engine().closeOutbound();
        }
    }

    @Test
    public void testNoCiphersRemainingFails()
    {
        HttpsConfig config = new HttpsConfig()
                .setAutomaticHttpsSharedSecret(TEST_SHARED_SECRET)
                .setHttpsIncludedCipherSuites("TLS_AES_.*")
                .setHttpsExcludedCipherSuites("TLS_AES_.*");

        assertThatThrownBy(() -> new ReloadableNettySslContext(config, "test", ClientCertificate.NONE, null))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("cipher");
    }

    @Test
    public void testOpenSslFallsBackToJdkForJdkOnlyCipher()
    {
        // TLS_DHE_RSA_WITH_AES_128_GCM_SHA256 is supported by JDK TLS but not BoringSSL
        HttpsConfig config = new HttpsConfig()
                .setAutomaticHttpsSharedSecret(TEST_SHARED_SECRET)
                .setHttpsIncludedCipherSuites("TLS_DHE_RSA_WITH_AES_128_GCM_SHA256")
                .setHttpsExcludedCipherSuites("");

        ReloadableNettySslContext context = new ReloadableNettySslContext(config, "test", ClientCertificate.NONE, null);
        SslHandler handler = (SslHandler) context.newSslHandler(ByteBufAllocator.DEFAULT);
        try {
            assertThat(handler.engine().getEnabledCipherSuites()).containsExactly("TLS_DHE_RSA_WITH_AES_128_GCM_SHA256");
        }
        finally {
            handler.engine().closeOutbound();
        }
    }
}
