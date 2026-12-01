package org.eclipse.jetty.client;

import org.eclipse.jetty.util.Pool;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

public final class ConnectionPoolAccessor
{
    private ConnectionPoolAccessor() {}

    public static Collection<Connection> getActiveConnections(AbstractConnectionPool pool)
    {
        return pool.getActiveConnections();
    }

    public static Collection<Connection> getConnections(AbstractConnectionPool pool)
    {
        // AbstractConnectionPool registers its internal pool as a bean. A single entry
        // snapshot cannot miss a connection moving between the active and idle states.
        Pool<?> internalPool = pool.getBean(Pool.class);
        if (internalPool == null) {
            return List.of();
        }
        return internalPool.stream()
                .filter(entry -> !entry.isTerminated())
                .map(Pool.Entry::getPooled)
                .filter(Objects::nonNull)
                .map(Connection.class::cast)
                .toList();
    }
}
