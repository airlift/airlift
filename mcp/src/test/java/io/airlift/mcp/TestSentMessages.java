package io.airlift.mcp;

import com.google.common.collect.ImmutableMap;
import com.google.common.io.Closer;
import com.google.inject.Key;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.Request;
import io.airlift.http.client.StreamingResponse;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.mcp.messages.SentMessages;
import io.airlift.mcp.messages.SentMessages.SentMessage;
import io.airlift.mcp.model.Icon;
import io.airlift.mcp.operations.legacy.sessions.ForSessionCaching;
import io.airlift.mcp.operations.legacy.sessions.SessionController;
import io.airlift.mcp.operations.legacy.sessions.SessionId;
import io.airlift.mcp.operations.legacy.sessions.StandardSessionController;
import io.airlift.mcp.storage.MemoryStorageController;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;

import static com.google.common.base.Throwables.getRootCause;
import static com.google.inject.Scopes.SINGLETON;
import static io.airlift.http.client.HeaderNames.ACCEPT;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.mcp.TestingClient.buildClient;
import static io.airlift.mcp.TestingIdentityMapper.EXPECTED_IDENTITY;
import static io.airlift.mcp.TestingIdentityMapper.IDENTITY_HEADER;
import static io.airlift.mcp.model.Constants.HEADER_LAST_EVENT_ID;
import static io.airlift.mcp.model.Constants.MCP_SESSION_ID;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestSentMessages
{
    @Parameter
    private String serverImplementation;

    private Closer closer;
    private TestingClient client;
    private TestingServer testingServer;
    private StandardSessionController sessionController;

    @BeforeParameterizedClassInvocation(injectArguments = false)
    public void startServer()
    {
        closer = Closer.create();
        testingServer = new TestingServer(serverImplementation, ImmutableMap.of(), Optional.empty(), builder -> builder
                .withIdentityMapper(TestingIdentity.class, binding -> binding.to(TestingIdentityMapper.class).in(SINGLETON))
                .withStorage(binding -> binding.to(MemoryStorageController.class).in(SINGLETON))
                .withLegacyBindings().withSessions(binding -> binding.to(StandardSessionController.class).in(SINGLETON))
                .addIcon("google", binding -> binding.toInstance(new Icon("https://www.gstatic.com/images/branding/searchlogo/ico/favicon.ico")))
                .withAllInClass(TestingEndpoints.class)
                .build());
        closer.register(testingServer);

        String baseUri = testingServer.injector().getInstance(TestingHttpServer.class).getBaseUrl().toString();

        client = buildClient(closer, baseUri, "client");

        sessionController = (StandardSessionController) testingServer.injector().getInstance(Key.get(SessionController.class, ForSessionCaching.class));
    }

    @AfterParameterizedClassInvocation(injectArguments = false)
    public void shutdown()
            throws IOException
    {
        if (closer != null) {
            closer.close();
        }
    }

    @Test
    public void testAdditionalMessages()
    {
        int totalMessages = 1234;
        int maxMessages = 100;
        int grouping = 12;

        SentMessages sentMessages = new SentMessages();

        int id = 0;
        while (id < totalMessages) {
            List<SentMessage> messages = new ArrayList<>();
            for (int j = 0; (j < grouping) && (id < totalMessages); ++j, ++id) {
                messages.add(new SentMessage("id-" + id, "dummy"));
            }
            sentMessages = sentMessages.withAdditionalMessages(messages, maxMessages);
        }

        assertThat(sentMessages.messages()).hasSize(maxMessages);

        List<SentMessage> expected = new ArrayList<>();
        for (int i = totalMessages - maxMessages; i < totalMessages; ++i) {
            expected.add(new SentMessage("id-" + i, "dummy"));
        }

        assertThat(sentMessages.messages()).isEqualTo(expected);
    }

    @Test
    public void testReplayEvents()
            throws Exception
    {
        SessionId sessionId = sessionController.sessionIds().iterator().next();

        // will cause list change events on the next GET
        client.mcpClient().callTool(CallToolRequest.builder("setVersion").arguments(ImmutableMap.of("type", "SYSTEM", "name", "tools")).build());
        client.mcpClient().callTool(CallToolRequest.builder("setVersion").arguments(ImmutableMap.of("type", "SYSTEM", "name", "prompts")).build());
        client.mcpClient().callTool(CallToolRequest.builder("setVersion").arguments(ImmutableMap.of("type", "SYSTEM", "name", "resources")).build());

        List<SentMessage> messages = new ArrayList<>();

        Future<?> future = null;

        try {
            BlockingQueue<SentMessage> queue = new LinkedBlockingQueue<>();
            future = Executors.newVirtualThreadPerTaskExecutor().submit(() -> eventStream(sessionId, Optional.empty(), queue));

            for (int i = 0; i < 3; ++i) {
                SentMessage message = queue.poll(10, SECONDS);
                assertThat(message).isNotNull();
                messages.add(message);
            }
        }
        finally {
            if (future != null) {
                future.cancel(true);
                future = null;
            }
        }

        List<SentMessage> replayedMessages = new ArrayList<>();

        try {
            BlockingQueue<SentMessage> queue = new LinkedBlockingQueue<>();
            future = Executors.newVirtualThreadPerTaskExecutor().submit(() -> eventStream(sessionId, Optional.of(messages.getFirst().id()), queue));

            for (int i = 0; i < 2; ++i) {
                SentMessage message = queue.poll(10, SECONDS);
                assertThat(message).isNotNull();
                replayedMessages.add(message);
            }
        }
        finally {
            if (future != null) {
                future.cancel(true);
            }
        }

        assertThat(replayedMessages).isEqualTo(messages.subList(1, messages.size()));
    }

    private void eventStream(SessionId sessionId, Optional<String> lastMessageId, Queue<SentMessage> queue)
    {
        URI uri = testingServer.injector().getInstance(HttpServerInfo.class).getHttpUri().resolve("/mcp");

        Request.Builder builder = prepareGet()
                .setUri(uri)
                .addHeader(ACCEPT, "application/json,text/event-stream")
                .addHeader(IDENTITY_HEADER, EXPECTED_IDENTITY)
                .addHeader(HeaderName.of(MCP_SESSION_ID), sessionId.id());
        lastMessageId.ifPresent(id -> builder.addHeader(HeaderName.of(HEADER_LAST_EVENT_ID), id));
        Request request = builder.build();

        try (StreamingResponse streamingResponse = testingServer.httpClient().executeStreaming(request)) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(streamingResponse.getInputStream(), UTF_8));

            while (!Thread.currentThread().isInterrupted()) {
                String idLine = reader.readLine();
                String dataLine = reader.readLine();
                String blankLine = reader.readLine();

                assertThat(idLine).startsWith("id: ");
                assertThat(dataLine).startsWith("data: ");
                assertThat(blankLine).isEmpty();

                queue.add(new SentMessage(idLine.substring("id: ".length()), dataLine.substring("data: ".length())));
            }
        }
        catch (Exception e) {
            if (getRootCause(e) instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            else {
                throw new RuntimeException(e);
            }
        }
    }
}
