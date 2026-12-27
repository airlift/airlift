package io.airlift.http.server.spi;

import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.util.Types;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static io.airlift.http.server.BinderUtils.qualifiedKey;

public final class GuiceBindingLookup
{
    private GuiceBindingLookup() {}

    @SuppressWarnings("unchecked")
    public static <T> Optional<T> findOptionalBinding(
            Optional<Injector> injectorOpt,
            Optional<Class<? extends Annotation>> qualifier,
            Class<T> type)
    {
        if (injectorOpt.isEmpty()) {
            return Optional.empty();
        }
        Injector injector = injectorOpt.orElseThrow();
        TypeLiteral<Optional<T>> optionalType = (TypeLiteral<Optional<T>>) TypeLiteral.get(Types.newParameterizedType(Optional.class, type));
        Key<Optional<T>> optionalKey = qualifiedKey(qualifier, optionalType);
        if (injector.getExistingBinding(optionalKey) != null) {
            return injector.getInstance(optionalKey);
        }
        Key<T> directKey = qualifiedKey(qualifier, type);
        if (injector.getExistingBinding(directKey) != null) {
            return Optional.of(injector.getInstance(directKey));
        }
        return Optional.empty();
    }
}
