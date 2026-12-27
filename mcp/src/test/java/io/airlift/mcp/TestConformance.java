package io.airlift.mcp;

import com.google.common.collect.ImmutableMap;
import com.google.common.io.Closer;
import com.google.inject.Scopes;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.mcp.operations.legacy.sessions.StandardSessionController;
import io.airlift.mcp.storage.MemoryStorageController;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.google.inject.Scopes.SINGLETON;
import static io.airlift.mcp.McpIdentity.Authenticated.authenticated;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestConformance
{
    @Parameter
    private String serverImplementation;

    private static final List<String> SCENARIOS = List.of(
            "http-header-validation",
            "server-stateless",
            "caching",
            "input-required-result-validate-input",
            "input-required-result-ignore-extra-params",
            "input-required-result-capability-check",
            "input-required-result-tampered-state",
            "input-required-result-result-type",
            "input-required-result-missing-input-response",
            "input-required-result-multi-round",
            "input-required-result-multiple-input-requests",
            "input-required-result-basic-elicitation",
            "input-required-result-basic-sampling",
            "input-required-result-basic-list-roots",
            "input-required-result-request-state",
            "input-required-result-non-tool-request",
            "input-required-result-unsupported-methods",
            "sep-2164-resource-not-found",
            "server-initialize",
            "logging-set-level",
            "ping",
            "completion-complete",
            "tools-list",
            "tools-call-simple-text",
            "tools-call-image",
            "tools-call-audio",
            "tools-call-embedded-resource",
            "tools-call-mixed-content",
            "tools-call-with-logging",
            "tools-call-error",
            "tools-call-with-progress",
            "tools-call-sampling",
            "tools-call-elicitation",
            "server-sse-multiple-streams",
            "resources-list",
            "resources-read-text",
            "resources-read-binary",
            "resources-templates-read",
            "resources-subscribe",
            "resources-unsubscribe",
            "prompts-list",
            "prompts-get-simple",
            "prompts-get-with-args",
            "prompts-get-embedded-resource",
            "prompts-get-with-image");

    private Closer closer;
    private ConformanceTestRunner conformanceTestRunner;

    @BeforeParameterizedClassInvocation(injectArguments = false)
    public void startServer()
    {
        closer = Closer.create();
        Map<String, String> properties = ImmutableMap.of("mcp.resource-subscription.cache-period", "1ms");

        TestingServer testingServer = closer.register(new TestingServer(serverImplementation, properties, Optional.empty(), builder -> builder
                .withStrictValidation()
                .withIdentityMapper(TestingIdentity.class, binding -> binding.toInstance(_ -> authenticated(new TestingIdentity("Mr. Tester"))))
                .withStorage(binding -> binding.to(MemoryStorageController.class).in(SINGLETON))
                .withLegacyBindings().withSessions(binding -> binding.to(StandardSessionController.class).in(Scopes.SINGLETON))
                .withAllInClass(ConformanceEndpoints.class)
                .build()));

        String mcpUri = testingServer.injector()
                .getInstance(TestingHttpServer.class)
                .getBaseUrl()
                .resolve("/mcp")
                .toString();

        conformanceTestRunner = new ConformanceTestRunner(mcpUri);
    }

    @AfterParameterizedClassInvocation(injectArguments = false)
    public void tearDown()
            throws Exception
    {
        if (closer != null) {
            closer.close();
        }
    }

    @ParameterizedTest
    @MethodSource("scenarioProvider")
    public void testConformance(String scenario)
    {
        String result = conformanceTestRunner.runTest(scenario);
        assertThat(result).contains("0 failed, 0 warnings");
    }

    static List<String> scenarioProvider()
    {
        return SCENARIOS;
    }
}
