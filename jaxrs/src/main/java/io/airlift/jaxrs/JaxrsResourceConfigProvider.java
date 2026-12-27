package io.airlift.jaxrs;

import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import org.glassfish.jersey.server.ResourceConfig;

import java.lang.annotation.Annotation;
import java.util.Optional;
import java.util.Set;

import static io.airlift.jaxrs.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;
import static org.glassfish.jersey.CommonProperties.OUTBOUND_CONTENT_LENGTH_BUFFER;
import static org.glassfish.jersey.server.ServerProperties.RESPONSE_SET_STATUS_OVER_SEND_ERROR;

public class JaxrsResourceConfigProvider
        implements Provider<ResourceConfig>
{
    private final Optional<Class<? extends Annotation>> qualifier;
    private Injector injector;
    private volatile ResourceConfig resourceConfig;

    public JaxrsResourceConfigProvider(Optional<Class<? extends Annotation>> qualifier)
    {
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Inject
    public void setInjector(Injector injector)
    {
        this.injector = requireNonNull(injector, "injector is null");
    }

    @Override
    public ResourceConfig get()
    {
        ResourceConfig cached = resourceConfig;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            cached = resourceConfig;
            if (cached == null) {
                Set<Object> singletons = injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<>() {}));
                cached = new JaxrsResourceConfig(singletons)
                        .register(new JerseyHttpExchangeBinder())
                        .register(RemoteAddressFeature.class)
                        .setProperties(ImmutableMap.of(
                                RESPONSE_SET_STATUS_OVER_SEND_ERROR, "true",
                                OUTBOUND_CONTENT_LENGTH_BUFFER, "0"));
                resourceConfig = cached;
            }
            return cached;
        }
    }
}
