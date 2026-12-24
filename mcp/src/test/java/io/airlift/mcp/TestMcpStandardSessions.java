package io.airlift.mcp;

import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import static io.airlift.mcp.TestMcp.Mode.STANDARD_SESSIONS;

@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestMcpStandardSessions
        extends TestMcp
{
    public TestMcpStandardSessions()
    {
        super(STANDARD_SESSIONS);
    }
}
