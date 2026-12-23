package io.airlift.jaxrs;

import java.util.Optional;

import static java.util.Objects.requireNonNull;

record SimpleRemoteAddress(Optional<String> address)
        implements RemoteAddress
{
    static final RemoteAddress EMPTY = new SimpleRemoteAddress(Optional.empty());

    SimpleRemoteAddress
    {
        requireNonNull(address, "address is null");
    }
}
