package io.airlift.jaxrs;

import java.util.Optional;

/**
 * Remote client address for the current JAX-RS request, injectable via {@code @Context}.
 * <p>
 * The address reflects Airlift's {@code http-server.process-forwarded} policy as applied by Jetty
 * before the servlet runs. It is empty when the request did not pass through Airlift's servlet
 * container (for example, in an in-memory test that registers {@link RemoteAddressFeature}) or
 * when the underlying transport has no remote address.
 * <p>
 * When injected as a resource method parameter, {@code RemoteAddress} is an immutable value that
 * can safely be kept past the request (for example, across async execution). When injected into a
 * field on a singleton provider such as a filter or exception mapper, it is a request-scoped proxy
 * that must be read while the request is active.
 */
public interface RemoteAddress
{
    Optional<String> address();

    static RemoteAddress of(String address)
    {
        return new SimpleRemoteAddress(Optional.of(address));
    }

    static RemoteAddress empty()
    {
        return SimpleRemoteAddress.EMPTY;
    }
}
