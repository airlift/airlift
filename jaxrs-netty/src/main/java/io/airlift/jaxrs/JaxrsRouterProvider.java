package io.airlift.jaxrs;

import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import tools.jackson.databind.json.JsonMapper;

import java.lang.annotation.Annotation;
import java.util.Optional;
import java.util.Set;

import static io.airlift.jaxrs.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;

public class JaxrsRouterProvider
        implements Provider<JaxrsRouter>
{
    private final Optional<Class<? extends Annotation>> qualifier;
    private Injector injector;
    private volatile JaxrsRouter router;

    public JaxrsRouterProvider(Optional<Class<? extends Annotation>> qualifier)
    {
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Inject
    public void setInjector(Injector injector)
    {
        this.injector = requireNonNull(injector, "injector is null");
    }

    @Override
    public JaxrsRouter get()
    {
        JaxrsRouter cached = router;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            cached = router;
            if (cached == null) {
                Set<Object> singletons = injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Set<Object>>() {}));
                JsonMapper jsonMapper = injector.getInstance(JsonMapper.class);
                cached = JaxrsRouter.fromComponents(jsonMapper, singletons);
                router = cached;
            }
            return cached;
        }
    }
}
