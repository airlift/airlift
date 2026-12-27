package io.airlift.mcp;

import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import static io.airlift.mcp.TestMcp.Mode.SESSIONLESS;

@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestMcpSessionless
        extends TestMcp
{
    public TestMcpSessionless()
    {
        super(SESSIONLESS);
    }
}
