/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.CostCalculator;
import com.standardapplied.helios.core.common.CostEstimate;
import com.standardapplied.helios.core.model.BlockingModel;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Model;
import com.standardapplied.helios.core.model.Response;
import com.standardapplied.helios.core.model.Response.Usage;
import com.standardapplied.helios.core.model.Role;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.hooks.HookOutcome;
import com.standardapplied.helios.session.hooks.PostToolUseHook;
import com.standardapplied.helios.session.hooks.PreToolUseHook;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.permissions.PermissionMode;
import com.standardapplied.helios.session.test.EventCollector;
import com.standardapplied.helios.session.test.SpanCapture;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.testing.ScriptedModel;
import io.opentelemetry.api.common.AttributeKey;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Acceptance tests for parallel dispatch of contiguous concurrency-safe tool calls in one model
 * turn, bounded by {@link SessionLimits#maxConcurrentToolCalls()}.
 */
final class ParallelToolDispatchTest {

  private final CountDownLatch cleanup = new CountDownLatch(1);

  @AfterEach
  void releaseFixtures() {
    cleanup.countDown();
  }

  private static ToolBinding tool(
      String name, ToolCategory category, com.standardapplied.helios.core.tool.ToolExecutor exec) {
    return ToolBinding.newBuilder(
            Tool.newBuilder().withName(name).withDescription(name).withExecutor(exec).build())
        .withCategory(category)
        .withConcurrencySafe(category == ToolCategory.READ)
        .build();
  }

  private static ToolCall call(String id, String name, String arg) {
    return new ToolCall(id, name, Map.of("id", arg));
  }

  @Test
  void readToolCallsRunConcurrentlyAndCompleteInCallOrderWithMeterOnLast() {
    var bothEntered = new CountDownLatch(2);
    var secondFinished = new CountDownLatch(1);
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              var id = (String) args.get("id");
              bothEntered.countDown();
              Await.latch("both read calls to run concurrently", bothEntered);
              if ("first".equals(id)) {
                Await.latch("the second call to finish before the first", secondFinished);
              } else {
                secondFinished.countDown();
              }
              return ToolResult.success("result-" + id);
            });
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "first"), call("c2", "fetch", "second"))
            .withTextTurn("done")
            .build();
    var events = new EventCollector();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withMeter(TurnMeter.standard())
            .build();

    try (var session = AgentSession.open(options)) {
      events.read(session.events());
      var terminal = Await.value("run", session.send("go"));
      assertInstanceOf(ResultMessage.Success.class, terminal);
    }
    events.awaitDone();

    var results = events.eventsOf(QueryEvent.ToolResult.class);
    assertEquals(
        List.of("result-first", "result-second"),
        results.stream().map(event -> event.result().output()).toList());

    var secondRequest = model.calls().get(1);
    var toolMessages =
        secondRequest.stream().filter(message -> message.role() == Role.TOOL).toList();
    assertEquals(2, toolMessages.size());
    assertEquals("c1", toolMessages.get(0).toolCallId());
    assertEquals("result-first", toolMessages.get(0).content());
    assertEquals("c2", toolMessages.get(1).toolCallId());
    assertTrue(toolMessages.get(1).content().startsWith("result-second\n["));
  }

  @Test
  void nonConcurrencySafeToolActsAsBarrierBetweenParallelWaves() {
    var wave1 = new CountDownLatch(2);
    var wave2 = new CountDownLatch(2);
    var wave1Done = new AtomicInteger();
    var writeFinished = new AtomicInteger();
    var wave1Overlap = new CopyOnWriteArrayList<String>();
    var reader =
        tool(
            "read",
            ToolCategory.READ,
            (args, ctx) -> {
              var id = (String) args.get("id");
              if (id.startsWith("w1")) {
                wave1.countDown();
                Await.latch("wave 1 overlap", wave1);
                wave1Overlap.add(id);
                wave1Done.incrementAndGet();
              } else {
                assertEquals(1, writeFinished.get(), "wave 2 must start after write barrier");
                wave2.countDown();
                Await.latch("wave 2 overlap", wave2);
              }
              return ToolResult.success("read-" + id);
            });
    var writer =
        tool(
            "write",
            ToolCategory.WRITE,
            (args, ctx) -> {
              assertEquals(2, wave1Done.get(), "write barrier must wait for all wave 1 reads");
              writeFinished.incrementAndGet();
              return ToolResult.success("written");
            });
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                call("c1", "read", "w1-a"),
                call("c2", "read", "w1-b"),
                call("c3", "write", "mid"),
                call("c4", "read", "w2-a"),
                call("c5", "read", "w2-b"))
            .withTextTurn("done")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withTool(reader)
            .withTool(writer)
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("run", session.send("go")));
    }

    assertEquals(2, wave1Overlap.size());
    var toolIds =
        model.calls().get(1).stream()
            .filter(message -> message.role() == Role.TOOL)
            .map(Message::toolCallId)
            .toList();
    assertEquals(List.of("c1", "c2", "c3", "c4", "c5"), toolIds);
  }

  @Test
  void maxConcurrentToolCallsCapsParallelismAndOneForcesSerial() {
    var active = new AtomicInteger();
    var peak = new AtomicInteger();
    var firstTwoEntered = new CountDownLatch(2);
    var reader =
        tool(
            "probe",
            ToolCategory.READ,
            (args, ctx) -> {
              var current = active.incrementAndGet();
              peak.accumulateAndGet(current, Math::max);
              try {
                if (firstTwoEntered.getCount() > 0) {
                  firstTwoEntered.countDown();
                  Await.latch("two concurrent calls under cap 2", firstTwoEntered);
                }
                return ToolResult.success("ok-" + args.get("id"));
              } finally {
                active.decrementAndGet();
              }
            });
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                call("c1", "probe", "1"),
                call("c2", "probe", "2"),
                call("c3", "probe", "3"),
                call("c4", "probe", "4"))
            .withTextTurn("done")
            .build();
    var capped =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withLimits(SessionLimits.newBuilder().withMaxConcurrentToolCalls(2).build())
            .build();

    try (var session = AgentSession.open(capped)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("capped run", session.send("go")));
    }
    assertEquals(2, peak.get());

    var serialTrace = new CopyOnWriteArrayList<String>();
    var serialReader =
        tool(
            "probe",
            ToolCategory.READ,
            (args, ctx) -> {
              var id = (String) args.get("id");
              serialTrace.add("enter-" + id);
              serialTrace.add("exit-" + id);
              return ToolResult.success("s-" + id);
            });
    var serialModel =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "probe", "1"), call("c2", "probe", "2"))
            .withTextTurn("done")
            .build();
    var serial =
        SessionOptions.newBuilder()
            .withModel(serialModel)
            .withTool(serialReader)
            .withLimits(SessionLimits.newBuilder().withMaxConcurrentToolCalls(1).build())
            .build();

    try (var session = AgentSession.open(serial)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("serial run", session.send("go")));
    }
    assertEquals(List.of("enter-1", "exit-1", "enter-2", "exit-2"), serialTrace);
  }

  @Test
  void parallelSubagentsRunConcurrentlyRollUpSpendAndLinkOwnSpans() {
    var bothRunning = new CountDownLatch(2);
    var pricing =
        CostCalculator.staticTable(Map.of("m", new CostCalculator.Pricing(1_000_000L, 1_000_000L)));
    Model childModel =
        new BlockingModel() {
          @Override
          public Response<Void> chat(List<Message> messages, List<Tool> tools) {
            bothRunning.countDown();
            Await.latch("both child subagents to overlap", bothRunning);
            var prompt = messages.getLast().content();
            return Response.newBuilder()
                .withContent("child:" + prompt)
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
    var capture = new SpanCapture();
    var childOptions =
        SessionOptions.newBuilder()
            .withModel(childModel)
            .withCostCalculator(pricing)
            .withOpenTelemetry(capture.openTelemetry())
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .build();
    var parentModel =
        ScriptedModel.newBuilder()
            .withId("m")
            .withToolCallsTurn(
                Usage.of(2, 1),
                new ToolCall("c-a", AgentTool.NAME, Map.of("agent", "worker", "prompt", "alpha")),
                new ToolCall("c-b", AgentTool.NAME, Map.of("agent", "worker", "prompt", "beta")))
            .withTextTurn("merged", Usage.of(3, 2))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(parentModel)
            .withCostCalculator(pricing)
            .withOpenTelemetry(capture.openTelemetry())
            .withPermission(Permission.empty(PermissionMode.BYPASS_PERMISSIONS))
            .withSubagent(new Subagent("worker", "runs a task", childOptions))
            .build();

    ResultMessage terminal;
    try (var session = AgentSession.open(options)) {
      terminal = Await.value("parallel subagents run", session.send("fan out"));
    }

    var success = assertInstanceOf(ResultMessage.Success.class, terminal);
    assertEquals("merged", success.result());
    assertEquals(new CostEstimate(38L), success.cost());
    var toolMessages =
        parentModel.calls().get(1).stream().filter(message -> message.role() == Role.TOOL).toList();
    assertEquals(
        List.of("child:alpha", "child:beta"), toolMessages.stream().map(Message::content).toList());

    var spans = capture.spans();
    var toolCallIdKey = AttributeKey.stringKey("gen_ai.tool.call.id");
    var parentToolCallKey = AttributeKey.stringKey("helios.parent.tool_call_id");
    for (var callId : List.of("c-a", "c-b")) {
      var toolSpan =
          spans.stream()
              .filter(span -> callId.equals(span.getAttributes().get(toolCallIdKey)))
              .findFirst()
              .orElseThrow();
      var childSpan =
          spans.stream()
              .filter(span -> callId.equals(span.getAttributes().get(parentToolCallKey)))
              .findFirst()
              .orElseThrow();
      assertEquals(toolSpan.getSpanId(), childSpan.getParentSpanId());
    }
  }

  @Test
  void skillToolRunsSeriallySoLoadThenReadFileInOneTurnSucceeds() {
    var skill =
        Skill.newBuilder()
            .withName("guide")
            .withDescription("project guide")
            .withInstructions("follow the guide")
            .withFile("ref.md", () -> "reference text")
            .build();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                new ToolCall("c1", SkillTool.NAME, Map.of("skill", "guide")),
                new ToolCall("c2", SkillTool.NAME, Map.of("skill", "guide", "file", "ref.md")))
            .withTextTurn("done")
            .build();
    var options = SessionOptions.newBuilder().withModel(model).withSkill(skill).build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("skill run", session.send("go")));
    }

    var toolMessages =
        model.calls().get(1).stream().filter(message -> message.role() == Role.TOOL).toList();
    assertTrue(toolMessages.get(0).content().contains("follow the guide"));
    assertTrue(toolMessages.get(1).content().contains("reference text"));
  }

  @Test
  void preToolUseBlockInParallelWavePreservesOrderAndDoesNotConsumeSlot() {
    var bothRunning = new CountDownLatch(2);
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              var id = (String) args.get("id");
              if ("one".equals(id) || "three".equals(id)) {
                bothRunning.countDown();
                Await.latch("c1 and c3 to overlap while c2 is blocked", bothRunning);
              }
              return ToolResult.success("ok-" + id);
            });
    PreToolUseHook blockMiddle =
        (call, ctx) ->
            "two".equals(call.arguments().get("id"))
                ? HookOutcome.block("blocked two")
                : HookOutcome.cont();
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                call("c1", "fetch", "one"),
                call("c2", "fetch", "two"),
                call("c3", "fetch", "three"),
                call("c4", "fetch", "four"))
            .withTextTurn("done")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(blockMiddle)
            .withLimits(SessionLimits.newBuilder().withMaxConcurrentToolCalls(2).build())
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("run", session.send("go")));
    }

    var outputs =
        model.calls().get(1).stream()
            .filter(message -> message.role() == Role.TOOL)
            .map(Message::content)
            .toList();
    assertEquals(4, outputs.size());
    assertEquals("ok-one", outputs.get(0));
    assertTrue(outputs.get(1).contains("blocked two"));
    assertEquals("ok-three", outputs.get(2));
    assertEquals("ok-four", outputs.get(3));
  }

  @Test
  void preToolUseStopMidWaveCancelsLaunchedSibling() {
    var started = new CountDownLatch(1);
    var cancelled = new CountDownLatch(1);
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              ctx.cancellation().onCancel(cancelled::countDown);
              started.countDown();
              try {
                cleanup.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return ToolResult.failure("stopped");
            });
    PreToolUseHook stopOnSecond =
        (call, ctx) -> {
          if ("two".equals(call.arguments().get("id"))) {
            Await.latch("c1 to start before c2 stops", started);
            return HookOutcome.stop("halted-on-two");
          }
          return HookOutcome.cont();
        };
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .withTextTurn("after")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(stopOnSecond)
            .build();

    try (var session = AgentSession.open(options)) {
      var terminal = Await.value("run", session.send("go"));
      assertEquals(
          "halted-on-two", assertInstanceOf(ResultMessage.Success.class, terminal).result());
    }
    Await.latch("c1 to be cancelled when c2 stops", cancelled);
  }

  @Test
  void postToolUseStopMidWaveCancelsSiblingAndMarksItNotRun() {
    var secondStarted = new CountDownLatch(1);
    var secondCancelled = new CountDownLatch(1);
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              if ("two".equals(args.get("id"))) {
                ctx.cancellation().onCancel(secondCancelled::countDown);
                secondStarted.countDown();
                try {
                  cleanup.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return ToolResult.failure("stopped");
              }
              Await.latch("c2 to start before c1 finishes", secondStarted);
              return ToolResult.success("first-ok");
            });
    PostToolUseHook stopAfterFirst = (call, result, ctx) -> HookOutcome.stop("early-stop");
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .withTextTurn("after")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(stopAfterFirst)
            .build();

    try (var session = AgentSession.open(options)) {
      var r1 = Await.value("run 1", session.send("go"));
      assertEquals("early-stop", assertInstanceOf(ResultMessage.Success.class, r1).result());
      Await.latch("c2 to be cancelled", secondCancelled);
      Await.value("run 2", session.send("next"));
    }

    var secondRequest = model.calls().get(1);
    var toolMessages =
        secondRequest.stream().filter(message -> message.role() == Role.TOOL).toList();
    assertEquals("first-ok", toolMessages.get(0).content());
    assertTrue(toolMessages.get(1).content().contains("not run"));
  }

  @Test
  void hostErrorInSecondParallelCallFailsRunWithoutEmittingSpuriousToolResult() {
    var sentinel = new AssertionError("second call boom");
    var firstStarted = new CountDownLatch(1);
    var firstCancelled = new CountDownLatch(1);
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              if ("one".equals(args.get("id"))) {
                ctx.cancellation().onCancel(firstCancelled::countDown);
                firstStarted.countDown();
                try {
                  cleanup.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return ToolResult.failure("stopped");
              }
              Await.latch("c1 to start before c2 throws", firstStarted);
              throw sentinel;
            });
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .build();
    var events = new EventCollector();
    var options = SessionOptions.newBuilder().withModel(model).withTool(reader).build();

    try (var session = AgentSession.open(options)) {
      events.read(session.events());
      assertSame(sentinel, Await.failure("run failure", session.send("go")));
    }
    events.awaitDone();
    Await.latch("c1 to be cancelled by sibling Error", firstCancelled);
    assertEquals(List.of(), events.eventsOf(QueryEvent.ToolResult.class));
  }

  @Test
  void blockedFirstCallInWaveRunsImmediatelyAndRespectsPostToolUseStop() {
    var executions = new AtomicInteger();
    var reader =
        tool(
            "fetch",
            ToolCategory.READ,
            (args, ctx) -> {
              executions.incrementAndGet();
              return ToolResult.success("ok");
            });
    PreToolUseHook blockFirst =
        (call, ctx) ->
            "one".equals(call.arguments().get("id"))
                ? HookOutcome.block("blocked one")
                : HookOutcome.cont();
    PostToolUseHook stopOnFirst = (call, result, ctx) -> HookOutcome.stop("stopped-after-block");
    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(call("c1", "fetch", "one"), call("c2", "fetch", "two"))
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withTool(reader)
            .withHook(blockFirst)
            .withHook(stopOnFirst)
            .build();

    try (var session = AgentSession.open(options)) {
      var terminal = Await.value("run", session.send("go"));
      assertEquals(
          "stopped-after-block", assertInstanceOf(ResultMessage.Success.class, terminal).result());
    }
    assertEquals(0, executions.get());
  }
}
