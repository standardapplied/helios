# Helios

Helios is a lightweight, explicit agentic framework for Java 25+. It gives you a provider-agnostic
`Model` interface (Anthropic, Gemini, OpenAI) and `AgentSession` — a streamable, steerable agent
loop with tools, permissions, hooks, stream idle and tool timeouts, durable storage, and
OpenTelemetry tracing.

No annotation-driven DI, no reflection magic, 9 runtime jars (3.7 MiB) for core + session +
Anthropic. Published to [Maven Central](https://central.sonatype.com/namespace/com.standardapplied)
under `com.standardapplied`. MIT licensed.

> **Benchmark:** See how Helios 3.2.2 compares against LangChain4j, Google ADK, Spring AI,
> LangGraph4j, and Embabel on sustained throughput, memory, GC, and fault handling in the
> [six-framework benchmark write-up](https://standardapplied.com/field-intelligence/benchmarking-six-java-agent-frameworks/)
> and reproducible [benchmark repo](https://github.com/standardapplied/helios-benchmark).

## Install

Requires **Java 25+**. Most applications need `helios-session` and one provider:

```xml
<properties>
  <helios.version>3.2.3</helios.version>
</properties>

<dependency>
  <groupId>com.standardapplied</groupId>
  <artifactId>helios-session</artifactId>
  <version>${helios.version}</version>
</dependency>
<dependency>
  <groupId>com.standardapplied</groupId>
  <artifactId>helios-anthropic</artifactId> <!-- or helios-gemini, helios-openai -->
  <version>${helios.version}</version>
</dependency>
```

JPMS module names match the artifacts (`com.standardapplied.helios.session`,
`com.standardapplied.helios.anthropic`, etc.).

## Quick start

### A session with tools

`AgentSession` runs the multi-turn loop with tools, limits, permissions, and memory. The
`workspace` preset equips `Read`, `Glob`, `Grep`, and `LS` over a confined directory:

<!-- snippet: QuickStarts#workspaceSession -->
```java
try (var session =
    AgentSession.open(SessionPresets.workspace(model, Path.of("/path/to/repo")).build())) {
  var terminal =
      session.runBlocking(UserMessage.text("Summarise the public API of the session module."));
  System.out.println(((ResultMessage.Success) terminal).result());
}
```

### A model call

For a direct single-turn call without a session loop:

<!-- snippet: ProviderSnippets#modelCall -->
```java
try (var model =
    new AnthropicProvider()
        .create(
            AnthropicModelId.CLAUDE_SONNET_5_5.id(),
            ModelConfig.newBuilder().withApiKey(System.getenv("ANTHROPIC_API_KEY")).build())) {
  var response =
      model.chat(
          List.of(
              Message.system("You are a helpful assistant."),
              Message.user("What is the capital of France?")),
          List.of());
  System.out.println(response.content());
}
```

### The HTTP surface

`helios-runtime` exposes sessions over HTTP + SSE (loopback-only unless authentication is wired):

<!-- snippet: HttpSnippets#localServer -->
```java
try (var model =
        new AnthropicProvider()
            .create(
                AnthropicModelId.CLAUDE_SONNET_5_5.id(),
                ModelConfig.of(System.getenv("ANTHROPIC_API_KEY")));
    var server =
        RuntimeServer.builder()
            .withRegistry(SessionRegistry.inMemory())
            .withOptionsFactory(
                request ->
                    SessionPresets.minimal(model).withSessionId(request.sessionId()).build())
            .withoutAuthentication()
            .withPort(8080)
            .build()) {
  System.in.read();
}
```

## Modules

| Artifact | Purpose | External dependencies |
|---|---|---|
| `helios-core` | `Model`, `Tool`, `OutputSchema`, `Provenanced<T>`, `FaultTolerance`, `SecretRegistry`, `Cloak`, cost tracking | none |
| `helios-session` | `AgentSession`, `SessionPresets`, hooks, permissions, workspace tools, memory, compaction, stores | Jackson 3, OTel API |
| `helios-anthropic` | Anthropic Claude provider (Messages API) | Jackson 3 |
| `helios-gemini` | Google Gemini provider (Interactions API) | Jackson 3 |
| `helios-openai` | OpenAI provider (Responses API) | Jackson 3 |
| `helios-runtime` | HTTP + SSE server for sessions | Helidon SE, Jackson 3 |
| `helios-repl` | Sandboxed JShell execution (`Execute` tool, separate child JVM + RPC socket) | Jackson 3 |
| `helios-onnx` | Local embeddings and GLiNER PII detection | ONNX Runtime, DJL Tokenizers |
| `helios-persistence` | PostgreSQL session, trace, span, annotation, and prompt stores | Helidon DbClient, PostgreSQL JDBC, OTel SDK |
| `helios-skills` | `SKILL.md` Agent Skills discovery and loading | Jackson 3 YAML |
| `helios-testing` | Deterministic `ScriptedModel` and `ScriptedTool` for tests and evals | Jackson 3 |

## Documentation

- [Sessions](docs/sessions.md) — runs, limits, events, persistence, compaction, failures
- [Tools, permissions and hooks](docs/tools-and-permissions.md) — custom tools, `CommandGrant`, rules, hook phases
- [Subagents and skills](docs/subagents-and-skills.md) — `Agent` tool and `SKILL.md` folders
- [Providers and models](docs/providers.md) — streaming, structured output, caching, budgets, fault tolerance
- [Observability and persistence](docs/observability-and-persistence.md) — OpenTelemetry spans and PostgreSQL stores
- [Sandboxed execution and embeddings](docs/sandbox-and-embeddings.md) — `helios-repl` and `helios-onnx`
- [HTTP surface](docs/http.md) — routes, approvals, auth, and request limits
- [Security](docs/security.md) — secret redaction, reversible PII `Cloak`, sandbox model, workspace confinement

## Production readiness

- **Hardened defaults:** fail-secure HTTP (auth required off loopback), per-session secret redaction before history/hooks/events, reversible PII `Cloak`, descriptor-based workspace confinement on Linux, isolated child-JVM JShell sandbox, bounded per-reader event buffers, and unswallowed `Error` propagation.
- **Quality gate:** CI holds every library module to ≥95% instruction and ≥90% branch coverage (JaCoCo), plus PMD, CPD, ArchUnit, Javadoc, and live provider tests before release.
- **Known limitations:** pin a version (releases can change public API — see [`CHANGELOG.md`](CHANGELOG.md)); strict workspace confinement is Linux-only (`x86_64`/`AArch64` with native access); the JShell sandbox needs an OS container/VM boundary for untrusted code; `FinishReason.LENGTH` ends the run rather than silently truncating; trace payloads store verbatim unless a redactor is configured.

## Building

```bash
./mvnw -B clean verify   # tests, coverage, PMD/CPD/ArchUnit, compiled README/doc snippets
mvn spotless:apply       # Google Java Format (2-space indent)
```

See [AGENTS.md](AGENTS.md#quality-gate) for quality-gate rules, [CONTRIBUTING.md](CONTRIBUTING.md)
for contribution guidelines, and [SECURITY.md](SECURITY.md) for vulnerability reporting. Every Java
block in this README and in `docs/` is compiled and every relative link is checked by the build.

## License

[MIT](LICENSE)
