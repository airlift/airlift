package org.eclipse.jetty.client;

import org.eclipse.jetty.util.Pool;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public final class ConnectionPoolAccessor
{
    private ConnectionPoolAccessor() {}

    public static Collection<Connection> getActiveConnections(AbstractConnectionPool pool)
    {
        return pool.getActiveConnections();
    }

    public static Collection<Connection> getIdleConnections(AbstractConnectionPool pool)
    {
        return pool.getIdleConnections();
    }

    public static Collection<Connection> getAllConnections(AbstractConnectionPool pool)
    {
        Pool<Connection> entries = pool.getBean(Pool.class);
        if (entries == null) {
            return List.of();
        }
        return entries.stream()
                .map(Pool.Entry::getPooled)
                .collect(Collectors.toList());
    }
}
