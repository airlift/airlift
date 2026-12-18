package io.airlift.jaxrs.netty;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a JAX-RS resource class or method as non-blocking so it executes
 * directly on the Netty event loop thread without offloading to a virtual
 * or worker thread.
 *
 * <p>When enabled, response filters, entity serialization, and response
 * compression for that endpoint also run on the event loop thread; keep
 * handlers and response payloads fast and non-blocking.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface NonBlocking {}
