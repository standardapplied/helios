/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Role;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.execution.ExecuteTool;
import com.standardapplied.helios.session.execution.ExecutionProvider;
import com.standardapplied.helios.session.execution.ExecutionRequest;
import com.standardapplied.helios.session.execution.ExecutionResult;
import com.standardapplied.helios.session.execution.Runtime;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.permissions.PermissionMode;
import com.standardapplied.helios.session.test.EventCollector;
import com.standardapplied.helios.session.test.LogCapture;
import com.standardapplied.helios.session.test.RedactedLogs;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.testing.ScriptedModel;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ToolOutputSpilloverTest {

  private static final ToolOutputSpillover.SpillContext SAMPLE_CTX =
      new ToolOutputSpillover.SpillContext("sess-1", "run-1", 1L, "call-1", "Execute", 1_024);

  // ── factories & SpillContext validation ───────────────────────────────────

  @Test
  void disabledReturnsEmptyAndIsASingleton() {
    assertSame(ToolOutputSpillover.disabled(), ToolOutputSpillover.disabled());
    assertTrue(ToolOutputSpillover.disabled().spill(SAMPLE_CTX, "data").isEmpty());
  }

  @Test
  void toDirectoryRejectsInvalidArguments() {
    assertEquals(
        "directory must not be null",
        assertThrows(NullPointerException.class, () -> ToolOutputSpillover.toDirectory(null))
            .getMessage());
    assertEquals(
        "directory must not be null",
        assertThrows(
                NullPointerException.class, () -> ToolOutputSpillover.toDirectory(null, "/spill"))
            .getMessage());
    assertEquals(
        "referencePrefix must not be null",
        assertThrows(
                NullPointerException.class,
                () -> ToolOutputSpillover.toDirectory(Path.of("/tmp"), null))
            .getMessage());
    assertEquals(
        "referencePrefix must not be blank",
        assertThrows(
                IllegalArgumentException.class,
                () -> ToolOutputSpillover.toDirectory(Path.of("/tmp"), "  "))
            .getMessage());
  }

  @Test
  void spillContextRejectsInvalidArguments() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext(" ", "r", 1L, "c", "t", 1_024));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext("s", " ", 1L, "c", "t", 1_024));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext("s", "r", 0L, "c", "t", 1_024));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext("s", "r", 1L, " ", "t", 1_024));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext("s", "r", 1L, "c", " ", 1_024));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ToolOutputSpillover.SpillContext("s", "r", 1L, "c", "t", 0));
  }

  // ── DirectoryToolOutputSpillover behaviour ────────────────────────────────

  @Test
  void toDirectoryWritesOwnerOnlyFilesNormalizesPrefixAndAvoidsCollisions(@TempDir Path tempDir)
      throws IOException {
    var nested = tempDir.resolve("a/b");
    var spillover = ToolOutputSpillover.toDirectory(nested);
    assertThrows(NullPointerException.class, () -> spillover.spill(null, "x"));
    assertThrows(NullPointerException.class, () -> spillover.spill(SAMPLE_CTX, null));

    var ref1 = spillover.spill(SAMPLE_CTX, "payload-1").orElseThrow();
    var file1 = Path.of(ref1);
    assertTrue(file1.isAbsolute());
    assertEquals(nested.toAbsolutePath().normalize(), file1.getParent());
    assertEquals("sess-1-0001.txt", file1.getFileName().toString());
    assertEquals("payload-1", Files.readString(file1, StandardCharsets.UTF_8));
    if (file1.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      assertEquals(
          "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file1)));
    }

    var secondInstance = ToolOutputSpillover.toDirectory(nested, "/container/spill///");
    var ref2 = secondInstance.spill(SAMPLE_CTX, "payload-2").orElseThrow();
    assertTrue(ref2.startsWith("/container/spill/sess-1-0001-"), ref2);
    assertTrue(ref2.endsWith(".txt"), ref2);
    var file2Name = ref2.substring("/container/spill/".length());
    assertEquals("payload-2", Files.readString(nested.resolve(file2Name), StandardCharsets.UTF_8));
    assertEquals("payload-1", Files.readString(file1, StandardCharsets.UTF_8));

    var rootPrefix = ToolOutputSpillover.toDirectory(nested, "/");
    var rootRef =
        rootPrefix
            .spill(new ToolOutputSpillover.SpillContext("...", "r", 1L, "c", "t", 1_024), "dots")
            .orElseThrow();
    assertEquals("/session-0001.txt", rootRef);
    assertEquals("dots", Files.readString(nested.resolve("session-0001.txt")));

    var sanitizedCtx =
        new ToolOutputSpillover.SpillContext(
            "AbZ_0-9.a/b:c*" + "x".repeat(80), "r", 1L, "c", "t", 1_024);
    var sanitizedRef = spillover.spill(sanitizedCtx, "long").orElseThrow();
    assertNotEquals("", sanitizedRef);
    var sanitizedName = Path.of(sanitizedRef).getFileName().toString();
    assertTrue(sanitizedName.startsWith("AbZ_0-9.a_b_c_"), sanitizedName);
    assertTrue(sanitizedName.length() <= 64 + "-0002.txt".length(), sanitizedName);
  }

  @Test
  void toDirectoryWrapsIoFailureInUncheckedIOException(@TempDir Path tempDir) throws IOException {
    var regularFile = Files.writeString(tempDir.resolve("not-a-dir"), "x");
    var spillover = ToolOutputSpillover.toDirectory(regularFile);
    assertThrows(UncheckedIOException.class, () -> spillover.spill(SAMPLE_CTX, "data"));
  }

  // ── end-to-end session integration ────────────────────────────────────────

  @Test
  void spilloverRunsOnlyWhenOversizedReceivesRedactedTextAndKeepsMeterIntact(@TempDir Path dir)
      throws IOException {
    var secrets = new SecretRegistry();
    secrets.register("DB_PASS", "super-secret-password-42");

    var bigPayload =
        "HEAD:" + "x".repeat(600) + "super-secret-password-42" + "y".repeat(600) + ":TAIL";
    var tool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Dump")
                    .withDescription("dumps output")
                    .withExecutor(
                        (args, ctx) ->
                            ToolResult.success(
                                Boolean.TRUE.equals(args.get("big")) ? bigPayload : "small"))
                    .build())
            .withCategory(ToolCategory.READ)
            .build();

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Dump", Map.of("big", false)))
            .withToolCallsTurn(new ToolCall("c2", "Dump", Map.of("big", true)))
            .withTextTurn("done")
            .build();

    var spillCalls = new AtomicInteger();
    var directorySpill = ToolOutputSpillover.toDirectory(dir);
    ToolOutputSpillover countingSpill =
        (ctx, redacted) -> {
          spillCalls.incrementAndGet();
          return directorySpill.spill(ctx, redacted);
        };

    var limits = SessionLimits.newBuilder().withMaxToolResultChars(1_024).build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withSessionId("spill-sess")
            .withLimits(limits)
            .withSecretRegistry(secrets)
            .withTool(tool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withToolOutputSpillover(countingSpill)
            .withMeter(snap -> "[meter-tail:" + snap.turnIndex() + "]")
            .build();

    var collector = new EventCollector();
    try (var session = AgentSession.open(options)) {
      collector.read(session.events());
      assertInstanceOf(ResultMessage.Success.class, session.runBlocking(UserMessage.text("go")));
    }
    collector.awaitDone();
    var events = collector.eventsOf(QueryEvent.ToolResult.class);
    assertEquals(2, events.size());
    assertFalse(events.get(1).result().output().contains("super-secret-password-42"));
    assertTrue(events.get(1).result().output().contains("<redacted:DB_PASS>"));
    assertTrue(events.get(1).result().output().length() > 1_024);

    assertEquals(1, spillCalls.get());
    var spilledFile = dir.resolve("spill-sess-0001.txt");
    var onDisk = Files.readString(spilledFile, StandardCharsets.UTF_8);
    assertFalse(onDisk.contains("super-secret-password-42"));
    assertTrue(onDisk.contains("<redacted:DB_PASS>"));
    assertTrue(onDisk.startsWith("HEAD:"));
    assertTrue(onDisk.endsWith(":TAIL"));

    var toolMessages =
        model.calls().get(2).stream()
            .filter(m -> m.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertEquals("small\n[meter-tail:1]", toolMessages.get(0));
    var truncated = toolMessages.get(1);
    assertTrue(truncated.contains("; full output: " + spilledFile.toAbsolutePath()), truncated);
    assertTrue(truncated.endsWith("\n[meter-tail:2]"), truncated);
  }

  @Test
  void customSpilloverHandlesPercentEncodingSecretsEmptyNullBlankAndRuntimeExceptions() {
    var secrets = new SecretRegistry();
    secrets.register("TOK", "tok-spill-secret-7777");
    var big = "a".repeat(1_200);
    var tool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Big")
                    .withDescription("big")
                    .withExecutor((args, ctx) -> ToolResult.success(big))
                    .build())
            .withCategory(ToolCategory.READ)
            .build();

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Big", Map.of()))
            .withToolCallsTurn(new ToolCall("c2", "Big", Map.of()))
            .withToolCallsTurn(new ToolCall("c3", "Big", Map.of()))
            .withToolCallsTurn(new ToolCall("c4", "Big", Map.of()))
            .withToolCallsTurn(new ToolCall("c5", "Big", Map.of()))
            .withTextTurn("done")
            .build();

    ToolOutputSpillover spillover =
        (ctx, redacted) ->
            switch ((int) ctx.turnIndex()) {
              case 1 -> Optional.of("  s3://bucket/a%20b/tok-spill-secret-7777.txt  ");
              case 2 -> Optional.empty();
              case 3 -> null;
              case 4 -> Optional.of("   ");
              default -> throw new IllegalStateException("disk full tok-spill-secret-7777");
            };

    var records = new CopyOnWriteArrayList<LogRecord>();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withLimits(SessionLimits.newBuilder().withMaxToolResultChars(1_024).build())
            .withSecretRegistry(secrets)
            .withTool(tool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withToolOutputSpillover(spillover)
            .build();

    try (var capture = LogCapture.of(AgentSessionImpl.class, records);
        var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, session.runBlocking(UserMessage.text("go")));
    }

    var toolMessages =
        model.calls().get(5).stream()
            .filter(m -> m.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertTrue(
        toolMessages.get(0).contains("; full output: s3://bucket/a%20b/<redacted:TOK>.txt]"),
        toolMessages.get(0));
    assertFalse(toolMessages.get(0).contains("tok-spill-secret-7777"));
    for (var i = 1; i < 5; i++) {
      assertTrue(
          toolMessages.get(i).contains("the tool result limit is 1024 chars]\n"),
          toolMessages.get(i));
      assertFalse(toolMessages.get(i).contains("full output:"), toolMessages.get(i));
    }

    var warning =
        records.stream()
            .filter(r -> r.getLevel() == Level.WARNING && r.getMessage().contains("spillover"))
            .findFirst()
            .orElseThrow();
    assertFalse(RedactedLogs.text(warning).contains("tok-spill-secret-7777"));
    assertTrue(RedactedLogs.text(warning).contains("<redacted:TOK>"));
  }

  @Test
  void customSpilloverWrappingAnErrorEndsTheSession() {
    var sentinel = new AssertionError("spillover fatal");
    var tool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Big")
                    .withDescription("big")
                    .withExecutor((args, ctx) -> ToolResult.success("a".repeat(1_200)))
                    .build())
            .withCategory(ToolCategory.READ)
            .build();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Big", Map.of()))
            .withTextTurn("never")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withLimits(SessionLimits.newBuilder().withMaxToolResultChars(1_024).build())
            .withTool(tool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withToolOutputSpillover(
                (ctx, text) -> {
                  throw new CompletionException("wrapped", sentinel);
                })
            .build();

    try (var session = AgentSession.open(options)) {
      var future = session.send(UserMessage.text("go"));
      assertSame(sentinel, Await.failure("the run to fail", future));
    }
  }

  @Test
  void sessionHonorsPerCallTimeoutResolverClampedToMaxToolTimeout() {
    var observedDeadlines = new ArrayList<Duration>();
    var timedTool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Timed")
                    .withDescription("records deadline")
                    .withExecutor(
                        (args, ctx) -> {
                          observedDeadlines.add(ctx.deadline());
                          return ToolResult.success("ok");
                        })
                    .build())
            .withCategory(ToolCategory.EXECUTION)
            .withTimeoutResolver(
                args ->
                    args.get("sec") instanceof Integer s
                        ? Optional.of(Duration.ofSeconds(s))
                        : Optional.empty())
            .build();

    var seenRequest = new AtomicReference<ExecutionRequest>();
    ExecutionProvider provider =
        new ExecutionProvider() {
          @Override
          public Set<Runtime> supportedRuntimes() {
            return Set.of(Runtime.BASH);
          }

          @Override
          public ExecutionResult execute(
              SessionContext session, ExecutionRequest request, CancellationToken cancellation) {
            seenRequest.set(request);
            return new ExecutionResult(0, "ok\n", "", Duration.ofMillis(1), false);
          }
        };

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                new ToolCall("c1", "Timed", Map.of()),
                new ToolCall("c2", "Timed", Map.of("sec", 180)),
                new ToolCall("c3", "Timed", Map.of("sec", 900)),
                new ToolCall(
                    "c4",
                    ExecuteTool.NAME,
                    Map.of("runtime", "BASH", "script", "echo hi", "timeoutSeconds", 180)))
            .withTextTurn("done")
            .build();

    var limits =
        SessionLimits.newBuilder()
            .withToolTimeoutDefault(Duration.ofSeconds(30))
            .withMaxToolTimeout(Duration.ofMinutes(5))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withLimits(limits)
            .withTool(timedTool)
            .withExecutionProvider(provider)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, session.runBlocking(UserMessage.text("run")));
    }

    assertEquals(
        List.of(Duration.ofSeconds(30), Duration.ofSeconds(180), Duration.ofMinutes(5)),
        observedDeadlines);
    assertEquals(Duration.ofSeconds(180), seenRequest.get().timeout());
  }
}
