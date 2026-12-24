package io.airlift.http.server.spi;

import io.airlift.http.server.ConnectionStats;
import jakarta.annotation.Nullable;

import java.security.cert.X509Certificate;
import java.util.List;

public interface HttpServerInstance
{
    void start()
            throws Exception;

    void stop()
            throws Exception;

    void join()
            throws InterruptedException;

    @Nullable
    ConnectionStats getHttpConnectionStats();

    @Nullable
    ConnectionStats getHttpsConnectionStats();

    @Nullable
    Long getDaysUntilCertificateExpiration();

    List<X509Certificate> getCertificates();

    @Nullable
    default Object getBackendManagedObject()
    {
        return null;
    }
}
