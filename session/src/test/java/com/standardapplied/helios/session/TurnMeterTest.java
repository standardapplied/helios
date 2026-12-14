/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.CostCalculator;
import com.standardapplied.helios.core.common.CostEstimate;
import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.model.FinishReason;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Response;
import com.standardapplied.helios.core.model.Response.Usage;
import com.standardapplied.helios.core.model.Role;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.hooks.HookOutcome;
import com.standardapplied.helios.session.hooks.PostToolUseHook;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.permissions.PermissionMode;
import com.standardapplied.helios.session.test.EventCollector;
import com.standardapplied.helios.session.test.LogCapture;
import com.standardapplied.helios.session.test.RedactedLogs;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.testing.ScriptedModel;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;

final class TurnMeterTest {

  private static final Usage SAMPLE_USAGE =
      Usage.newBuilder()
          .withInputTokens(6_200)
          .withCacheReadInputTokens(28_000)
          .withOutputTokens(1_950)
          .build();

  // ── factories & formatting ────────────────────────────────────────────────

  @Test
  void disabledReturnsEmptyStringAndIsASingleton() {
    assertSame(TurnMeter.disabled(), TurnMeter.disabled());
    assertEquals("", TurnMeter.disabled().format(snapshot(Optional.empty(), OptionalLong.empty())));
  }

  @Test
  void standardFormatsWithoutCostWhenUntracked() {
    assertSame(TurnMeter.standard(), TurnMeter.standard());
    var formatted = TurnMeter.standard().format(snapshot(Optional.empty(), OptionalLong.empty()));
    assertEquals(
        "[meter] turn 3/100 | context 12,400 / 180,000 tokens | total in 34,200 (cached 28,000)"
            + " out 1,950 | 1.5/60.0 min",
        formatted);
  }

  @Test
  void standardFormatsCostWithoutAndWithBudget() {
    var noBudget =
        TurnMeter.standard()
            .format(snapshot(Optional.of(CostEstimate.ofMicroUsd(41_200L)), OptionalLong.empty()));
    assertEquals(
        "[meter] turn 3/100 | context 12,400 / 180,000 tokens | total in 34,200 (cached 28,000)"
            + " out 1,950 | $0.0412 | 1.5/60.0 min",
        noBudget);

    var wholeCentBudget =
        TurnMeter.standard()
            .format(
                snapshot(
                    Optional.of(CostEstimate.ofMicroUsd(41_200L)),
                    OptionalLong.of(5 * CostEstimate.MICRO_USD_PER_USD)));
    assertEquals(
        "[meter] turn 3/100 | context 12,400 / 180,000 tokens | total in 34,200 (cached 28,000)"
            + " out 1,950 | $0.0412 / $5.00 | 1.5/60.0 min",
        wholeCentBudget);

    var subCentBudget =
        TurnMeter.standard()
            .format(
                snapshot(Optional.of(CostEstimate.ofMicroUsd(1_200L)), OptionalLong.of(5_000L)));
    assertEquals(
        "[meter] turn 3/100 | context 12,400 / 180,000 tokens | total in 34,200 (cached 28,000)"
            + " out 1,950 | $0.0012 / $0.0050 | 1.5/60.0 min",
        subCentBudget);
  }

  @Test
  void standardRejectsNullSnapshot() {
    assertEquals(
        "snapshot must not be null",
        assertThrows(NullPointerException.class, () -> TurnMeter.standard().format(null))
            .getMessage());
  }

  // ── Snapshot validation ───────────────────────────────────────────────────

  @Test
  void snapshotAcceptsZeroContextTokensAndZeroElapsed() {
    var snap =
        new TurnMeter.Snapshot(
            1,
            10,
            0,
            1_000,
            Usage.of(0, 0),
            Optional.empty(),
            OptionalLong.empty(),
            Duration.ZERO,
            Duration.ofMinutes(5));
    assertEquals(0L, snap.contextTokens());
    assertEquals(Duration.ZERO, snap.elapsed());
  }

  @Test
  void snapshotRejectsInvalidArguments() {
    var validWall = Duration.ofMinutes(10);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                0,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                0,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                -1,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                0,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                null,
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                null,
                OptionalLong.empty(),
                Duration.ZERO,
                validWall));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnMeter.Snapshot(
                1, 10, 0, 1_000, Usage.of(0, 0), Optional.empty(), null, Duration.ZERO, validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.of(0L),
                Duration.ZERO,
                validWall));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                null,
                validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ofSeconds(-1),
                validWall));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TurnMeter.Snapshot(
                1,
                10,
                0,
                1_000,
                Usage.of(0, 0),
                Optional.empty(),
                OptionalLong.empty(),
                Duration.ZERO,
                Duration.ZERO));
  }

  // ── end-to-end session integration ────────────────────────────────────────

  @Test
  void meterAppendsOnlyToFinalToolResultInHistoryKeepingEventsAndHooksClean() {
    var now = new AtomicReference<>(Instant.parse("2026-06-01T12:00:00Z"));
    InstantSource clock = now::get;

    var turn1 =
        Response.newBuilder()
            .withToolCalls(
                List.of(
                    new ToolCall("c1", "Echo", Map.of("text", "first")),
                    new ToolCall("c2", "Echo", Map.of("text", "second"))))
            .withUsage(
                Usage.newBuilder()
                    .withInputTokens(600)
                    .withCacheReadInputTokens(400)
                    .withOutputTokens(200)
                    .build())
            .withFinishReason(FinishReason.TOOL_CALLS)
            .build();
    var model = ScriptedModel.newBuilder().withResponseTurn(turn1).withTextTurn("done").build();

    var echo =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Echo")
                    .withDescription("echoes text")
                    .withExecutor(
                        (args, ctx) -> {
                          now.set(now.get().plusSeconds(30));
                          return ToolResult.success(String.valueOf(args.get("text")));
                        })
                    .build())
            .withCategory(ToolCategory.READ)
            .build();

    var postOutputs = new ArrayList<String>();
    PostToolUseHook observer =
        (call, result, ctx) -> {
          postOutputs.add(result.output());
          return HookOutcome.cont();
        };

    var costCalculator =
        CostCalculator.staticTable(
            Map.of("scripted", CostCalculator.Pricing.ofUsdPerMillion(10.0, 20.0)));
    var limits =
        SessionLimits.newBuilder()
            .withMaxTurns(20)
            .withMaxContextTokens(50_000L)
            .withMaxBudgetMicroUsd(2 * CostEstimate.MICRO_USD_PER_USD)
            .withMaxWallClock(Duration.ofMinutes(10))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withClock(clock)
            .withLimits(limits)
            .withCostCalculator(costCalculator)
            .withTool(echo)
            .withHook(observer)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withMeter(TurnMeter.standard())
            .build();

    var collector = new EventCollector();
    try (var session = AgentSession.open(options)) {
      collector.read(session.events());
      var result = session.runBlocking(UserMessage.text("go"));
      assertInstanceOf(ResultMessage.Success.class, result);
    }
    collector.awaitDone();
    var toolEvents =
        collector.eventsOf(QueryEvent.ToolResult.class).stream()
            .map(e -> e.result().output())
            .toList();
    assertEquals(List.of("first", "second"), toolEvents);
    assertEquals(List.of("first", "second"), postOutputs);

    var secondTurnMessages = model.calls().get(1);
    var toolMessages =
        secondTurnMessages.stream()
            .filter(m -> m.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertEquals(2, toolMessages.size());
    assertEquals("first", toolMessages.get(0));
    var secondContent = toolMessages.get(1);
    assertTrue(secondContent.startsWith("second\n[meter] turn 1/20 | context "), secondContent);
    assertTrue(
        secondContent.contains(
            "/ 50,000 tokens | total in 1,000 (cached 400) out 200 | $0.0140 / $2.00 | 1.0/10.0"
                + " min"),
        secondContent);
  }

  @Test
  void meterHandlesEmptyAndTrailingNewlineOutputsAndSkippedOnPostToolStop() {
    var emptyTool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Empty")
                    .withDescription("returns empty or newline")
                    .withExecutor((args, ctx) -> ToolResult.success(String.valueOf(args.get("v"))))
                    .build())
            .withCategory(ToolCategory.READ)
            .build();

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Empty", Map.of("v", "")))
            .withToolCallsTurn(new ToolCall("c2", "Empty", Map.of("v", "line\n")))
            .withTextTurn("ok")
            .build();

    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(emptyTool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withMeter(snap -> "[m:" + snap.turnIndex() + "]")
            .build();
    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, session.runBlocking(UserMessage.text("go")));
    }

    var toolMessages =
        model.calls().get(2).stream()
            .filter(m -> m.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertEquals(List.of("[m:1]", "line\n[m:2]"), toolMessages);

    var meterCalls = new ArrayList<TurnMeter.Snapshot>();
    var stopModel =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Empty", Map.of("v", "x")))
            .build();
    PostToolUseHook stopper = (call, result, ctx) -> HookOutcome.stop("halted");
    var stopOptions =
        SessionOptions.newBuilder()
            .withModel(stopModel)
            .withTool(emptyTool)
            .withHook(stopper)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withMeter(
                snap -> {
                  meterCalls.add(snap);
                  return "[m]";
                })
            .build();
    try (var session = AgentSession.open(stopOptions)) {
      var res =
          assertInstanceOf(
              ResultMessage.Success.class, session.runBlocking(UserMessage.text("go")));
      assertEquals("halted", res.result());
    }
    assertEquals(List.of(), meterCalls);
  }

  @Test
  void customMeterRedactsSecretsIgnoresBlankHandlesBackwardsClockAndSwallowsRuntimeExceptions() {
    var secrets = new SecretRegistry();
    secrets.register("API_KEY", "sk-meter-secret-999999");

    var clockNow = new AtomicReference<>(Instant.parse("2026-06-01T12:00:00Z"));
    var step = new AtomicInteger();
    var tool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Tick")
                    .withDescription("ticks")
                    .withExecutor(
                        (args, ctx) -> {
                          var delta = step.incrementAndGet() == 1 ? -5L : 10L;
                          clockNow.set(clockNow.get().plusSeconds(delta));
                          return ToolResult.success("ok");
                        })
                    .build())
            .withCategory(ToolCategory.READ)
            .build();

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Tick", Map.of()))
            .withToolCallsTurn(new ToolCall("c2", "Tick", Map.of()))
            .withToolCallsTurn(new ToolCall("c3", "Tick", Map.of()))
            .withToolCallsTurn(new ToolCall("c4", "Tick", Map.of()))
            .withTextTurn("finished")
            .build();

    var records = new CopyOnWriteArrayList<LogRecord>();
    TurnMeter meter =
        snap ->
            switch ((int) snap.turnIndex()) {
              case 1 -> "  key=sk-meter-secret-999999 elapsed=" + snap.elapsed() + "  ";
              case 2 -> null;
              case 3 -> "   ";
              default -> throw new IllegalStateException("boom sk-meter-secret-999999");
            };

    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withClock(clockNow::get)
            .withSecretRegistry(secrets)
            .withTool(tool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withMeter(meter)
            .build();

    try (var capture = LogCapture.of(AgentSessionImpl.class, records);
        var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, session.runBlocking(UserMessage.text("go")));
    }

    var toolMessages =
        model.calls().get(4).stream()
            .filter(m -> m.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertEquals(
        List.of("ok\nkey=<redacted:API_KEY> elapsed=PT0S", "ok", "ok", "ok"), toolMessages);

    var warning =
        records.stream()
            .filter(r -> r.getLevel() == Level.WARNING && r.getMessage().contains("turn meter"))
            .findFirst()
            .orElseThrow();
    assertFalse(RedactedLogs.text(warning).contains("sk-meter-secret-999999"));
    assertTrue(RedactedLogs.text(warning).contains("<redacted:API_KEY>"));
  }

  @Test
  void customMeterWrappingAnErrorEndsTheSession() {
    var sentinel = new AssertionError("meter fatal");
    var tool =
        ToolBinding.newBuilder(
                Tool.newBuilder()
                    .withName("Ping")
                    .withDescription("ping")
                    .withExecutor((args, ctx) -> ToolResult.success("pong"))
                    .build())
            .withCategory(ToolCategory.READ)
            .build();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(new ToolCall("c1", "Ping", Map.of()))
            .withTextTurn("never")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(tool)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withMeter(
                snap -> {
                  throw new CompletionException("wrapped", sentinel);
                })
            .build();

    try (var session = AgentSession.open(options)) {
      var future = session.send(UserMessage.text("go"));
      assertSame(sentinel, Await.failure("the run to fail", future));
    }
  }

  private static TurnMeter.Snapshot snapshot(
      Optional<CostEstimate> cost, OptionalLong maxBudgetMicroUsd) {
    return new TurnMeter.Snapshot(
        3,
        100,
        12_400L,
        180_000L,
        SAMPLE_USAGE,
        cost,
        maxBudgetMicroUsd,
        Duration.ofSeconds(90),
        Duration.ofHours(1));
  }
}
