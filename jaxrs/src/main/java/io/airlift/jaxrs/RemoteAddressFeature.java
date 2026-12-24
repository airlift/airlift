package io.airlift.jaxrs;

import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import org.glassfish.jersey.inject.hk2.AbstractBinder;
import org.glassfish.jersey.model.Parameter.Source;
import org.glassfish.jersey.process.internal.RequestScoped;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.model.Parameter;
import org.glassfish.jersey.server.spi.internal.ValueParamProvider;

import java.util.function.Function;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

public class RemoteAddressFeature
        implements Feature
{
    public static final String REMOTE_ADDRESS_ATTRIBUTE = "io.airlift.jaxrs.remote-address";

    @Override
    public boolean configure(FeatureContext context)
    {
        context.register(new RemoteAddressBinder());
        context.register(new RemoteAddressValueParamProvider());
        return true;
    }

    private static RemoteAddress resolve(ContainerRequest request)
    {
        if (request.getProperty(REMOTE_ADDRESS_ATTRIBUTE) instanceof RemoteAddress remoteAddress) {
            return remoteAddress;
        }
        return RemoteAddress.empty();
    }

    private static final class RemoteAddressBinder
            extends AbstractBinder
    {
        @Override
        protected void configure()
        {
            bindFactory(RemoteAddressSupplier.class)
                    .to(RemoteAddress.class)
                    .proxy(true)
                    .proxyForSameScope(false)
                    .in(RequestScoped.class);
        }
    }

    static final class RemoteAddressSupplier
            implements Supplier<RemoteAddress>
    {
        private final ContainerRequest request;

        RemoteAddressSupplier(@Context ContainerRequest request)
        {
            this.request = requireNonNull(request, "request is null");
        }

        @Override
        public RemoteAddress get()
        {
            return resolve(request);
        }
    }

    private static final class RemoteAddressValueParamProvider
            implements ValueParamProvider
    {
        @Override
        public Function<ContainerRequest, ?> getValueProvider(Parameter parameter)
        {
            if ((parameter.getSource() == Source.CONTEXT) && RemoteAddress.class.equals(parameter.getRawType())) {
                return RemoteAddressFeature::resolve;
            }
            return null;
        }

        @Override
        public PriorityType getPriority()
        {
            return Priority.HIGH;
        }
    }
}
