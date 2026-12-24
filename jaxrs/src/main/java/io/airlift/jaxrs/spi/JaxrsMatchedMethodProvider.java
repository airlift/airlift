package io.airlift.jaxrs.spi;

import io.airlift.jaxrs.JaxrsMatchedMethod;

import java.util.Optional;

public interface JaxrsMatchedMethodProvider
{
    Optional<JaxrsMatchedMethod> getMatchedMethod();
}
