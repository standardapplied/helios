/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.CostCalculator;
import com.standardapplied.helios.core.model.BlockingModel;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Model;
import com.standardapplied.helios.core.model.Response;
import com.standardapplied.helios.core.model.Response.Usage;
import com.standardapplied.helios.core.model.Role;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.core.test.Uninterruptible;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolExecutor;
import com.standardapplied.helios.core.tool.ToolOutcome;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.hooks.HookOutcome;
import com.standardapplied.helios.session.hooks.PostToolUseHook;
import com.standardapplied.helios.session.hooks.PreToolUseHook;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.permissions.PermissionMode;
import com.standardapplied.helios.session.permissions.PermissionRule;
import com.standardapplied.helios.session.test.EventCollector;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.testing.ScriptedModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Edge-case and regression tests for parallel tool dispatch: built-in tool safety flags, abandoned
 * siblings across runs, host errors during ASK/Stop, shared parent budget across parallel
 * subagents, ready-head draining, interruption, and hook/spillover ordering.
 */
final class ParallelToolDispatchEdgeCasesTest {

  private final CountDownLatch cleanup = new CountDownLatch(1);

  @AfterEach
  void releaseFixtures() {
    cleanup.countDown();
  }

  private static ToolBinding concurrentRead(String name, ToolExecutor exec) {
    return ToolBinding.newBuilder(
            Tool.newBuilder().withName(name).withDescription(name).withExecutor(exec).build())
        .withCategory(ToolCategory.READ)
        .withConcurrencySafe(true)
        .build();
  }

  private static ToolCall call(String id, String name, String arg) {
    return new ToolCall(id, name, Map.of("id", arg));
  }

  @Test
  void stuckSiblingCancelledByPostToolUseStopBlocksNextRunUntilItEnds() {
    var stuckEntered = new CountDownLatch(1);
    var releaseStuck = new CountDownLatch(1);
    var okRuns = new AtomicInteger();
    var stuck =
        concurrentRead(
            "fetch",
            (args, ctx) -> {
              if ("two".equals(args.get("id"))) {
                stuckEntered.countDown();
                Uninterruptible.await(releaseStuck);
                return ToolResult.success("late");
              }
              Await.latch("stuck sibling to start", stuckEntered);
              return ToolResult.success("first-ok");
            });
    var ok =
        concurrentRead(
            "ok",
            (args, ctx) -> {
              okRuns.incrementAndGet();
              return ToolResult.success("healthy");
            });
    PostToolUseHook stopOnFirst =
        (call, result, ctx) ->
            "c1".equals(call.id()) ? HookOutcome.stop("early") : HookOutcome.cont();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .withToolCallsTurn(call("c3", "ok", "check"))
            .withTextTurn("run2-done")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(stuck)
            .withTool(ok)
            .withHook(stopOnFirst)
            .withLimits(SessionLimits.newBuilder().withStopGrace(Duration.ofMillis(20)).build())
            .build();
    var events = new EventCollector();

    try (var session = AgentSession.open(options)) {
      events.read(session.events());
      assertEquals(
          "early",
          assertInstanceOf(ResultMessage.Success.class, Await.value("run 1", session.send("go")))
              .result());
      assertEquals(
          "run2-done",
          assertInstanceOf(ResultMessage.Success.class, Await.value("run 2", session.send("next")))
              .result());
      releaseStuck.countDown();
    }
    events.awaitDone();

    assertEquals(0, okRuns.get());
    var c3 =
        events.eventsOf(QueryEvent.ToolResult.class).stream()
            .filter(event -> "c3".equals(event.call().id()))
            .findFirst()
            .orElseThrow();
    assertInstanceOf(ToolOutcome.Rejected.class, c3.result().outcome());
    assertTrue(c3.result().output().contains("did not stop"));
  }

  @Test
  void hostErrorDuringAskPromptInParallelWaveFailsRunWithoutSpuriousEvents() {
    var sentinel = new AssertionError("c1 failed while c2 asked");
    var c2Asked = new CountDownLatch(1);
    var first =
        concurrentRead(
            "first",
            (args, ctx) -> {
              Await.latch("c2 to enter ASK prompt", c2Asked);
              throw sentinel;
            });
    var second = concurrentRead("second", (args, ctx) -> ToolResult.success("never"));
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "first", "1"), call("c2", "second", "2"))
            .build();
    var permission =
        Permission.newBuilder(PermissionMode.DEFAULT).withAsk(PermissionRule.any("second")).build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withPermission(permission)
            .withTool(first)
            .withTool(second)
            .build();
    var events = new EventCollector();

    try (var session = AgentSession.open(options)) {
      events.read(session.events());
      var run = session.send("go");
      Await.until("c2 to enter ASK prompt", () -> !session.pendingQuestions().isEmpty());
      c2Asked.countDown();
      assertSame(sentinel, Await.failure("run failure", run));
    }
    events.awaitDone();

    assertEquals(List.of(), events.eventsOf(QueryEvent.ToolBlocked.class));
    assertEquals(List.of(), events.eventsOf(QueryEvent.ToolResult.class));
    assertEquals(List.of(), events.eventsOf(QueryEvent.RunEnded.class));
  }

  @Test
  void hostErrorConcurrentWithPostToolUseStopFailsRunWithoutRunEnded() {
    var sentinel = new AssertionError("sibling error during PostToolUse stop");
    var c2Failed = new CountDownLatch(1);
    var c1Finished = new CountDownLatch(1);
    var reader =
        concurrentRead(
            "fetch",
            (args, ctx) -> {
              if ("two".equals(args.get("id"))) {
                Await.latch("c1 to enter PostToolUse before c2 throws", c1Finished);
                throw sentinel;
              }
              return ToolResult.success("c1-ok");
            });
    PostToolUseHook stopAfterC2Fails =
        (call, result, ctx) -> {
          c1Finished.countDown();
          Await.until("sibling Error to cancel run token", () -> ctx.cancellation().isCancelled());
          c2Failed.countDown();
          return HookOutcome.stop("should-not-mask-error");
        };
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(stopAfterC2Fails)
            .build();
    var events = new EventCollector();

    try (var session = AgentSession.open(options)) {
      events.read(session.events());
      assertSame(sentinel, Await.failure("run failure", session.send("go")));
    }
    events.awaitDone();

    assertEquals(0, c2Failed.getCount());
    assertEquals(List.of(), events.eventsOf(QueryEvent.RunEnded.class));
  }

  @Test
  void parallelSubagentsHonorSharedParentBudgetCeilingAcrossTurns() {
    var turn1Accounted = new CountDownLatch(2);
    var childCalls = new AtomicInteger();
    var pricing =
        CostCalculator.staticTable(Map.of("m", new CostCalculator.Pricing(1_000_000L, 1_000_000L)));
    var stepTool =
        concurrentRead(
            "step",
            (args, ctx) -> {
              turn1Accounted.countDown();
              Await.latch("both parallel children to finish accounting turn 1", turn1Accounted);
              return ToolResult.success("stepped");
            });
    Model childModel =
        new BlockingModel() {
          @Override
          public Response<Void> chat(List<Message> messages, List<Tool> tools) {
            childCalls.incrementAndGet();
            return Response.newBuilder()
                .withToolCalls(List.of(new ToolCall("t1", "step", Map.of())))
                .withUsage(Usage.of(10, 5))
                .build();
          }

          @Override
          public String id() {
            return "m";
          }

          @Override
          public String provider() {
            return "test";
          }
        };
    var childOptions =
        SessionOptions.newBuilder()
            .withModel(childModel)
            .withCostCalculator(pricing)
            .withTool(stepTool)
            .withLimits(SessionLimits.newBuilder().withMaxTurns(4).build())
            .build();
    var parentModel =
        ScriptedModel.newBuilder()
            .withId("m")
            .withToolCallsTurn(
                Usage.of(1, 0),
                new ToolCall("c-a", AgentTool.NAME, Map.of("agent", "worker", "prompt", "a")),
                new ToolCall("c-b", AgentTool.NAME, Map.of("agent", "worker", "prompt", "b")))
            .withTextTurn("never", Usage.of(1, 0))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(parentModel)
            .withCostCalculator(pricing)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withLimits(SessionLimits.newBuilder().withMaxBudgetMicroUsd(20L).build())
            .withSubagent(new Subagent("worker", "runs a task", childOptions))
            .build();

    try (var session = AgentSession.open(options)) {
      var terminal = Await.value("budgeted run", session.send("go"));
      assertInstanceOf(ResultMessage.ErrorMaxBudgetUsd.class, terminal);
    }
    assertEquals(2, childCalls.get(), "neither child should start turn 2 once parent budget trips");
  }

  @Test
  void waveDrainsReadySubstitutedHeadBeforePlanningNextCall() {
    var plannedIds = new CopyOnWriteArrayList<String>();
    var reader = concurrentRead("fetch", (args, ctx) -> ToolResult.success("ok-" + args.get("id")));
    PreToolUseHook trackAndBlockTwo =
        (call, ctx) -> {
          var id = (String) call.arguments().get("id");
          plannedIds.add(id);
          return "two".equals(id) ? HookOutcome.block("blocked two") : HookOutcome.cont();
        };
    PostToolUseHook stopOnTwo =
        (call, result, ctx) ->
            "two".equals(call.arguments().get("id"))
                ? HookOutcome.stop("stopped-on-two")
                : HookOutcome.cont();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                call("c1", "fetch", "one"),
                call("c2", "fetch", "two"),
                call("c3", "fetch", "three"),
                call("c4", "fetch", "four"))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(trackAndBlockTwo)
            .withHook(stopOnTwo)
            .withLimits(SessionLimits.newBuilder().withMaxConcurrentToolCalls(2).build())
            .build();

    try (var session = AgentSession.open(options)) {
      var terminal = Await.value("run", session.send("go"));
      assertEquals(
          "stopped-on-two", assertInstanceOf(ResultMessage.Success.class, terminal).result());
    }
    assertEquals(List.of("one", "two", "three"), plannedIds);
  }

  @Test
  void interruptMidWaveCancelsAllInFlightSiblings() {
    var bothStarted = new CountDownLatch(2);
    var bothCancelled = new CountDownLatch(2);
    var reader =
        concurrentRead(
            "fetch",
            (args, ctx) -> {
              ctx.cancellation().onCancel(bothCancelled::countDown);
              bothStarted.countDown();
              try {
                cleanup.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return ToolResult.failure("interrupted");
            });
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .build();
    var options = SessionOptions.newBuilder().withModel(model).withTool(reader).build();

    try (var session = AgentSession.open(options)) {
      var run = session.send("go");
      Await.latch("both parallel calls to start", bothStarted);
      session.interrupt();
      Await.latch("both parallel calls to be cancelled", bothCancelled);
      assertInstanceOf(ResultMessage.Cancelled.class, Await.value("cancelled run", run));
    }
  }

  @Test
  void hooksAndSpilloverInParallelWavePreserveCallOrder() {
    var spillOrder = new CopyOnWriteArrayList<String>();
    var reader =
        concurrentRead(
            "fetch", (args, ctx) -> ToolResult.success((args.get("v") + "-").repeat(600)));
    PreToolUseHook mutateFirst =
        (call, ctx) ->
            "c1".equals(call.id())
                ? HookOutcome.mutateArgs(Map.of("v", "mutated"))
                : HookOutcome.cont();
    PostToolUseHook mutateSecond =
        (call, result, ctx) ->
            "c2".equals(call.id())
                ? HookOutcome.mutateResult("rewritten-" + "x".repeat(1_200))
                : HookOutcome.cont();
    ToolOutputSpillover spillover =
        (ctx, redacted) -> {
          spillOrder.add(ctx.toolCallId());
          return Optional.of("spill://" + ctx.toolCallId());
        };
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                new ToolCall("c1", "fetch", Map.of("v", "orig")),
                new ToolCall("c2", "fetch", Map.of("v", "two")))
            .withTextTurn("done")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(mutateFirst)
            .withHook(mutateSecond)
            .withToolOutputSpillover(spillover)
            .withLimits(SessionLimits.newBuilder().withMaxToolResultChars(1_024).build())
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("run", session.send("go")));
    }

    assertEquals(List.of("c1", "c2"), spillOrder);
    var toolMessages =
        model.calls().get(1).stream().filter(message -> message.role() == Role.TOOL).toList();
    assertTrue(toolMessages.get(0).content().startsWith("mutated-"));
    assertTrue(toolMessages.get(0).content().contains("full output: spill://c1"));
    assertTrue(toolMessages.get(1).content().startsWith("rewritten-"));
    assertTrue(toolMessages.get(1).content().contains("full output: spill://c2"));
  }
}
