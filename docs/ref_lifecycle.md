[◀︎ Airlift](../README.md) • [◀︎ Reference](../README.md#reference)

## Reference: Lifecycle/Bootstrapping

### @PostConstruct and @PreDestroy

Airlift enables the standard [@PostConstruct](https://docs.oracle.com/javase/8/docs/api/javax/annotation/PostConstruct.html) and [@PreDestroy](https://docs.oracle.com/javase/8/docs/api/javax/annotation/PreDestroy.html) annotations for objects injected/bound
via Airlift's Bootstrap. 

When the JVM shuts down, the JDK removes the log handlers from its own shutdown hook, which runs
at the same time as the hook that calls the `@PreDestroy` methods. To keep the messages that these
methods log, start the JVM with `-Djava.util.logging.manager=io.airlift.log.ShutdownLogManager`.
The lifecycle manager then keeps the handlers installed until it has stopped. This covers only
lifecycles that see the same `ShutdownLogManager` class as the JVM, not those in plugin class
loaders that load their own copy of Airlift. Root handlers that JUL would create lazily from its
configuration are not created during shutdown, so only root handlers installed before then are kept.
A stop that began before the JVM started shutting down, such as one with its own timeout, does not
hold the handlers, so the JVM can still exit while it runs.

### Lifecycle Manager

For additional lifecycle management you can inject the [LifeCycleManager](../bootstrap/src/main/java/io/airlift/bootstrap/LifeCycleManager.java) instance.

### Bootstrapping

The [Bootstrap](../bootstrap/src/main/java/io/airlift/bootstrap/Bootstrap.java) class is used
to initialize and start Airlift applications. See the [example](getting_started.md) for an example
usage of the Bootstrap class.
