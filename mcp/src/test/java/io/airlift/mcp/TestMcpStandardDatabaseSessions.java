package io.airlift.mcp;

import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import static io.airlift.mcp.TestMcp.Mode.STANDARD_DATABASE_SESSIONS;

@ParameterizedClass
@ValueSource(strings = "jetty")
public class TestMcpStandardDatabaseSessions
        extends TestMcp
{
    public TestMcpStandardDatabaseSessions()
    {
        super(STANDARD_DATABASE_SESSIONS);
    }
}
