package io.airlift.http.client.spi;

import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.util.Types;

import java.lang.annotation.Annotation;
import java.util.Optional;

public final class GuiceBindingLookup
{
    private GuiceBindingLookup() {}

    @SuppressWarnings("unchecked")
    public static <T> Optional<T> findOptionalBinding(
            Optional<Injector> injectorOpt,
            Optional<Class<? extends Annotation>> annotation,
            Class<T> type)
    {
        if (injectorOpt.isEmpty()) {
            return Optional.empty();
        }
        Injector injector = injectorOpt.orElseThrow();
        TypeLiteral<Optional<T>> optionalType = (TypeLiteral<Optional<T>>) TypeLiteral.get(Types.newParameterizedType(Optional.class, type));
        if (annotation.isPresent()) {
            Class<? extends Annotation> ann = annotation.orElseThrow();
            Key<Optional<T>> annotatedOptional = Key.get(optionalType, ann);
            if (injector.getExistingBinding(annotatedOptional) != null) {
                Optional<T> found = injector.getInstance(annotatedOptional);
                if (found.isPresent()) {
                    return found;
                }
            }
            Key<T> annotatedDirect = Key.get(type, ann);
            if (injector.getExistingBinding(annotatedDirect) != null) {
                return Optional.of(injector.getInstance(annotatedDirect));
            }
        }
        Key<Optional<T>> globalOptional = Key.get(optionalType);
        if (injector.getExistingBinding(globalOptional) != null) {
            return injector.getInstance(globalOptional);
        }
        Key<T> globalDirect = Key.get(type);
        if (injector.getExistingBinding(globalDirect) != null) {
            return Optional.of(injector.getInstance(globalDirect));
        }
        return Optional.empty();
    }
}
