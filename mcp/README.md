[◀︎ Airlift](../README.md)

# MCP server support

## Introduction

This module provides support for creating [MCP servers](https://modelcontextprotocol.io). There are several
variations of MCP servers defined by the standard. This module supports:

- Protocol version 2025-11-25 [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/changelog#major-changes)
- Stateless MCP servers [(see spec)](https://github.com/modelcontextprotocol/modelcontextprotocol/discussions?discussions_q=stateless)
- Streamable HTTP transport [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#streamable-http)
- Resources [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/resources)
- Resource templates [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/resources)
- Prompts [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/prompts)
- Tools [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)
- Ping [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/ping)
- Structured content [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/tools#structured-content)
- Progress notifications [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/progress)
- Completions [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/utilities/completion)
- Pagination [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/pagination)
- Sessions [(see spec)](https://modelcontextprotocol.io/docs/concepts/transports#session-management)
- Server-sent logging [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/server/utilities/logging)
- List changed events [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle#initialization)
- Subscriptions [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle#initialization)
- Cancellation [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/cancellation)
- Elicitation [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/client/elicitation)
- Sampling [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/client/sampling)
- Roots [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/client/roots)

This module does not currently support:

- Tasks [(see spec)](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/tasks)

This module currently supports these MCP extensions:

- MCP Apps [(see spec)](https://modelcontextprotocol.github.io/ext-apps/api/documents/Overview.html)
- MCP Skills [(see spec)](https://github.com/modelcontextprotocol/ext-skills/blob/main/specification/beta/skills.mdx)

## Creating tools, prompts, resources, and completions declaratively

```java
// in some class...

import com.google.common.collect.ImmutableList;
import io.airlift.mcp.McpDescription;
import io.airlift.mcp.McpPrompt;
import io.airlift.mcp.McpPromptCompletion;
import io.airlift.mcp.McpResource;
import io.airlift.mcp.McpResourceTemplate;
import io.airlift.mcp.McpResourceTemplateCompletion;
import io.airlift.mcp.McpTool;
import io.airlift.mcp.model.ResourceTemplateValues;

@McpTool(name = "add", description = "Adds two numbers")
public int addTwoNumbers(
        @McpDescription("first number to add") int a,
        @McpDescription("second number to add") int b)
{
    return a + b;
}

@McpPrompt(name = "greeting", description = "Generate a greeting message")
public String greeting(@McpDescription("Name of the person to greet") String name)
{
    return "Hello, " + name + "!";
}

@McpPromptCompletion(name = "greeting")
public List<String> nameCompletions(CompleteArgument argument)
{
    if (argument.name().equals("name")) {
        return ImmutableList.of("Jordan", "Rita", "Bobby", "Oliver", "Olive", "Steve")
                .stream()
                .filter(name -> name.toLowerCase().startsWith(argument.value().toLowerCase()))
                .collect(toImmutableList());
    }
    return ImmutableList.of();
}

@McpResource(name = "example1", uri = "file://example1.txt", description = "This is example1 resource.", mimeType = "text/plain")
public ResourceContents resource()
{
    return new ResourceContents("foo2", "file://example1.txt", "text/plain", "This is the content of file://example1.txt");
}

@McpResourceTemplate(name = "example1", uriTemplate = "file:{path1}/{path2}", description = "This is an example resource template", mimeType = "text/plain")
public ResourceContents resourceTemplate(ReadResourceRequest request, ResourceTemplateValues templateValues)
{
    return new ResourceContents("foo2", "file://example1.txt", "text/plain", "This is the content of file://example1.txt");
}

@McpResourceTemplateCompletion(uriTemplate = "file:{path1}/{path2}")
public List<String> resourceTemplateCompletion(CompleteArgument argument)
{
    if (argument.name().equals("id")) {
        return ImmutableList.of("manny", "moe", "jack")
                .stream()
                .filter(uri -> uri.toLowerCase().startsWith(argument.value().toLowerCase()))
                .collect(toImmutableList());
    }
    return ImmutableList.of();
}
```

Add the MCP server Guice module

```java
Module module = McpModule.builder()
    .addAllInClass(MyClassWithToolsPromptsEtc.class)
    .addAllInClass(MyOtherClassWithToolsPromptsEtc.class)
    .withIdentityMapper(YourIdentityType.class, binding -> binding.to(YourIdentityMapper.class).in(SINGLETON))
    .build();

// in your main module, etc.
binder.install(module);
```

## Creating tools, prompts, resources, and completions programmatically

Example of creating a tool programmatically:

- Create a [Tool](src/main/java/io/airlift/mcp/model/Tool.java) instance
- Register the tool with the [McpServer](src/main/java/io/airlift/mcp/McpServer.java) (which can be `@Inject`ed):

```java
mcpServer.addTool(tool, (requestContext, callToolRequest) -> {
    // ... etc ...
    return new CallToolResult(...);
});
```

Skills are added with `addSkill()` / `addSkillTemplate()`. The `Resource` must follow the same rules as `@McpSkill`
(URI `skill://<parentPath...>/<name>/SKILL.md`, MIME type `text/markdown`, and a description):

```java
Resource skill = new Resource("git-workflow", "skill://git-workflow/SKILL.md", Optional.of("Follow this team's Git conventions"), "text/markdown", OptionalLong.empty(), Optional.empty(), Optional.empty(), Optional.empty());
mcpServer.addSkill(skill, (requestContext, resource, readResourceRequest) -> {
    String content = mcpSkillBuilder(resource).addContent("...").buildSkill();
    return new ReadResourceResult(ImmutableList.of(new ResourceContents(resource.name(), resource.uri(), resource.mimeType(), content)));
}, false);
```

## Tester/Demo

Run [LocalServers](../src/test/java/io/airlift/mcp/LocalServer.java) to showcase an example testing MCP server.

e.g.

```shell
./mvnw -DskipTests install
./mvnw -DskipTests -pl mcp -Dexec.classpathScope=test -Dexec.mainClass=io.airlift.mcp.LocalServer -Dexec.arguments=8888 exec:java
```

In a separate terminal, run the MCP tester:

```shell
npx @modelcontextprotocol/inspector
```

A browser should open with the MCP Inspector tool. Set the "Transport Type" to
"Streamable HTTP". Change the URL to `http://localhost:8888/mcp` and click "Connect".

## Allowed parameters for declarative tools, prompts, resources, and completions

#### Tools

- Parameters can be:
    - `HttpServletRequest`
    - `McpRequestContext`
    - An Identity instance (via [McpIdentityMapper](src/main/java/io/airlift/mcp/McpIdentityMapper.java))
    - [CallToolRequest](src/main/java/io/airlift/mcp/model/CallToolRequest.java)
    - supported Java types
      - `String`
      - `boolean`, `Boolean`
      - `short`, `Short`, `int`, `Integer`, `long`, `Long`
      - `float`, `Float`, `double`, `Double`
      - `BigInteger`, `BigDecimal`
      - `Map<String, String>`
      - Collections of the above types
      - `Optional` of the above types
      - In addition, Java `record`s are supported that use the above types (including
        records of with fields that are records). Note: recursive definitions are not supported.
- Returns either:
    - `void`
    - the supported Java types
    - one of the [Content](src/main/java/io/airlift/mcp/model/Content.java) subtypes
    - [CallToolResult](src/main/java/io/airlift/mcp/model/CallToolResult.java)
    - [StructuredContentResult](src/main/java/io/airlift/mcp/model/StructuredContentResult.java)

#### Prompts

- Parameters can be:
    - `String` for the prompt arguments
    - `HttpServletRequest`
    - An Identity instance (via [McpIdentityMapper](src/main/java/io/airlift/mcp/McpIdentityMapper.java))
    - [GetPromptRequest](src/main/java/io/airlift/mcp/model/GetPromptRequest.java)
- Returns either:
    - `String`
    - one of the [Content](src/main/java/io/airlift/mcp/model/Content.java) subtypes
    - [GetPromptResult](src/main/java/io/airlift/mcp/model/GetPromptResult.java)

#### Resources

- Parameters can be:
    - `HttpServletRequest`
    - `McpRequestContext`
    - An Identity instance (via [McpIdentityMapper](src/main/java/io/airlift/mcp/McpIdentityMapper.java))
    - [Resource](src/main/java/io/airlift/mcp/model/Resource.java) - the source resource being read
    - [ReadResourceRequest](src/main/java/io/airlift/mcp/model/ReadResourceRequest.java)
- Returns either:
    - `String`
    - [ResourceContents](src/main/java/io/airlift/mcp/model/ResourceContents.java)
    - [List&lt;ResourceContents&gt;](src/main/java/io/airlift/mcp/model/ResourceContents.java)

#### ResourceTemplates

- Parameters can be:
    - `HttpServletRequest`
    - `McpRequestContext`
    - An Identity instance (via [McpIdentityMapper](src/main/java/io/airlift/mcp/McpIdentityMapper.java))
    - [ResourceTemplate](src/main/java/io/airlift/mcp/model/ResourceTemplate.java) - the source resource template being read
    - [ReadResourceRequest](src/main/java/io/airlift/mcp/model/ReadResourceRequest.java)
    - [ResourceTemplateValues](src/main/java/io/airlift/mcp/model/ResourceTemplateValues.java)
- Returns either:
    - `String`
    - [ResourceContents](src/main/java/io/airlift/mcp/model/ResourceContents.java)
    - [List&lt;ResourceContents&gt;](src/main/java/io/airlift/mcp/model/ResourceContents.java)

#### Completions (for prompts and resource templates)

- Parameters can be:
    - `HttpServletRequest`
    - `McpRequestContext`
    - An Identity instance (via [McpIdentityMapper](src/main/java/io/airlift/mcp/McpIdentityMapper.java))
    - [CompleteArgument](src/main/java/io/airlift/mcp/model/CompleteRequest.java)
    - [CompleteContext](src/main/java/io/airlift/mcp/model/CompleteRequest.java)
- Returns either:
    - [CompleteCompletion](src/main/java/io/airlift/mcp/model/CompleteResult.java)
    - `List<String>`

## Sessions

Airlift MCP servers can optionally be configured to support MCP [sessions](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#session-management).
Currently, sessions are required for
[server-sent logging](https://modelcontextprotocol.io/specification/2025-11-25/server/utilities/logging),
however that will likely change in a future version of the MCP spec.

To enable session support use the `withSessions()` method of the `McpModule`. For Production, a DB-backed,
resilient implementation of [StorageController](src/main/java/io/airlift/mcp/storage/StorageController.java) should be used. For testing, an in-memory implementation is provided:
[MemoryStorageController](src/main/java/io/airlift/mcp/storage/MemoryStorageController.java).

## Request validation

| Property | Default | Description |
|----------|---------|-------------|
| `mcp.max-request-size` | `16MB` | Maximum size of a request body. Bodies are held in memory. Larger `POST` bodies get a 400. |
| `mcp.allowed-origins` | not set | Comma-separated `Origin` header values to accept, such as `https://example.com`. Origins are not validated until this is set. After that, requests with any other `Origin` get a 403; requests without the header are not affected. Set this, especially for servers that listen on localhost or don't authenticate, to [prevent DNS rebinding](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#security-warning). |

## Apps

see: [McpApp](src/main/java/io/airlift/mcp/McpApp.java)

Airlift supports the [MCP Apps extension](https://modelcontextprotocol.github.io/ext-apps/api/documents/Overview.html).
You declare a tool as an MCP App by setting the `app` attribute of the `@McpTool` annotation using `@McpApp`. Airlift will
automatically create the MCP UI resource. You can refer to the same MCP app URI in other tools as long as the
`resourceUri` and `sourcePath` are the same. `sourcePath` refers to the path in your application of the compiled/built
app HTML file. See the examples for more details: [MapApp](src/test/java/io/airlift/mcp/MapApp.java) 
and [DebugApp](src/test/java/io/airlift/mcp/DebugApp.java).

## Skills

Airlift supports the [MCP Skills extension](https://github.com/modelcontextprotocol/ext-skills/blob/main/specification/beta/skills.mdx)
via the `@McpSkill` and `@McpSkillTemplate` annotations. An annotated method returns the content of the skill's
`SKILL.md` (use `McpSkillBuilder` to generate it). The skill is served as a normal resource at
`skill://<parentPath...>/<name>/SKILL.md` and is also:

- declared in the `io.modelcontextprotocol/skills` extension of the `server/discover` capabilities
- listed by `skills/list` (`@McpSkill` only - skill templates cannot be enumerated)
- returned by `skills/get` (both `@McpSkill` and any URI matching an `@McpSkillTemplate`)
- browsable via `resources/directory/read` for any `skill://` directory containing static resources, any explicit
  `inode/directory` resource, and the root directory of any `@McpSkillTemplate` instance. `directoryRead: true` is
  only declared when no resource template (including skill templates) can serve `skill://` URIs, as templated
  directories can't be enumerated

Skill entries carry the `SKILL.md` frontmatter and a manifest of the skill's files with SHA-256 digests. Any static
resource (e.g. an `@McpResource`) whose URI is under the skill's directory is a supporting file of that skill and is
included in its manifest. Skill content must be the same for every read - set `dynamic = true` for a skill whose
content changes between reads so that its entry advertises `"resources": "dynamic"` instead of digests. A skill is
also advertised as dynamic when a complete, stable manifest can't be published: when it contains a dynamic nested
skill, when a resource template can serve URIs under its directory, or when a supporting file's read doesn't
return exactly one content item.

A skill whose entry can't be built (e.g. its `SKILL.md` frontmatter is invalid) is omitted from `skills/list` and
fails `skills/get` with an internal error. The omission is logged as a warning the first time and at debug level
until the skill's entry next builds successfully.

Hosts are not required to load a skill exceeding the spec's per-skill limits (512 files or 16 MiB in total). Such a
skill is logged at debug level each time its entry is built.

`skills/list`, `skills/get`, and `resources/directory/read` are available with protocol `2026-07-28` and later. For
older protocols, skills are available as ordinary resources and a pointer to them is added to the server
instructions (disable via `McpMetadata.autoAddSkillInstructions`).

```java
@McpSkill(name = "git-workflow", description = "Follow this team's Git conventions for branching and commits")
public String gitWorkflow(Resource resource)
{
    return mcpSkillBuilder(resource)
            .addHeadingContent("Branching", 1)
            .addContent("See references/BRANCHING.md for naming rules.")
            .buildSkill();
}

@McpResource(name = "git-workflow-branching", uri = "skill://git-workflow/references/BRANCHING.md", mimeType = "text/markdown", description = "Branch naming rules")
public String gitWorkflowBranching()
{
    return "...";
}
```
