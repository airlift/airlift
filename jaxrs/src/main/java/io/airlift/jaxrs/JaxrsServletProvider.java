package io.airlift.jaxrs;

import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Provider;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.servlet.ServletContainer;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.Optional;

import static io.airlift.jaxrs.BinderUtils.qualifiedKey;
import static io.airlift.jaxrs.RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE;
import static java.util.Objects.requireNonNull;

public class JaxrsServletProvider
        implements Provider<Servlet>
{
    private final Optional<Class<? extends Annotation>> qualifier;
    private Injector injector;

    public JaxrsServletProvider(Optional<Class<? extends Annotation>> qualifier)
    {
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Inject
    public void setInjector(Injector injector)
    {
        this.injector = requireNonNull(injector, "injector is null");
    }

    @Override
    public Servlet get()
    {
        return new AirliftServletContainer(injector.getInstance(qualifiedKey(qualifier, ResourceConfig.class)));
    }

    private static final class AirliftServletContainer
            extends ServletContainer
    {
        private AirliftServletContainer(ResourceConfig resourceConfig)
        {
            super(resourceConfig);
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException
        {
            if (request.getAttribute(REMOTE_ADDRESS_ATTRIBUTE) == null) {
                String remoteAddr = request.getRemoteAddr();
                request.setAttribute(REMOTE_ADDRESS_ATTRIBUTE, (remoteAddr != null) ? RemoteAddress.of(remoteAddr) : RemoteAddress.empty());
            }
            super.service(request, response);
        }
    }
}
