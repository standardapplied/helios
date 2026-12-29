/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.hooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.FinishReason;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Model;
import com.standardapplied.helios.core.model.Response;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.QueryEvent;
import com.standardapplied.helios.session.UserMessage;
import com.standardapplied.helios.testing.ScriptedModel;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests for the phase-specific hook interfaces — invocation and overrides of name() and priority().
 */
final class HookSubtypesTest {

  private static final HookContext CTX = ctx();

  private static HookContext ctx() {
    return new DefaultHookContext(
        "sess-1", "run-1", 0, new CancellationToken(), ScriptedModel.newBuilder().build());
  }

  // ── direct invocation smoke ───────────────────────────────────────────────

  @Test
  void preToolUseInvokes() {
    PreToolUseHook hook = (call, ctx) -> HookOutcome.block("nope");
    var call = new ToolCall("c", "read", Map.of());
    var outcome = hook.beforeTool(call, CTX);
    assertInstanceOf(HookOutcome.Block.class, outcome);
  }

  @Test
  void postToolUseInvokes() {
    PostToolUseHook hook = (call, result, ctx) -> HookOutcome.cont();
    var call = new ToolCall("c", "read", Map.of());
    var result = ToolResult.success("ok");
    assertInstanceOf(HookOutcome.Continue.class, hook.afterTool(call, result, CTX));
  }

  @Test
  void preModelTurnInvokes() {
    PreModelTurnHook hook = (history, ctx) -> HookOutcome.cont();
    assertInstanceOf(
        HookOutcome.Continue.class, hook.beforeModelTurn(List.of(Message.user("hi")), CTX));
  }

  @Test
  void postModelTurnInvokes() {
    PostModelTurnHook hook = (response, ctx) -> HookOutcome.inject("more");
    var resp = Response.newBuilder().withContent("x").withFinishReason(FinishReason.STOP).build();
    var outcome = hook.afterModelTurn(resp, CTX);
    assertInstanceOf(HookOutcome.Inject.class, outcome);
  }

  @Test
  void preStopInvokes() {
    PreStopHook hook = (response, ctx) -> HookOutcome.stop("override");
    var resp = Response.newBuilder().withContent("x").withFinishReason(FinishReason.STOP).build();
    var outcome = hook.beforeStop(resp, CTX);
    assertInstanceOf(HookOutcome.Stop.class, outcome);
  }

  @Test
  void onUserMessageInvokes() {
    OnUserMessageHook hook = (msg, ctx) -> HookOutcome.mutateText("rewritten");
    var outcome = hook.onUserMessage(UserMessage.text("hi"), CTX);
    var m = assertInstanceOf(HookOutcome.MutateText.class, outcome);
    assertEquals("rewritten", m.text());
  }

  @Test
  void onStreamEventInvokes() {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    OnStreamEventHook hook = (event, ctx) -> calls.incrementAndGet();
    hook.onEvent(new QueryEvent.AssistantText("sess", "run-1", 1, Instant.now(), "x"), CTX);
    assertEquals(1, calls.get());
  }

  // ── custom name + priority overrides ──────────────────────────────────────

  @Test
  void customNameOverride() {
    PreToolUseHook hook =
        new PreToolUseHook() {
          @Override
          public HookOutcome.PreToolUse beforeTool(ToolCall call, HookContext ctx) {
            return HookOutcome.cont();
          }

          @Override
          public String name() {
            return "MyHook";
          }
        };
    assertEquals("MyHook", hook.name());
  }

  @Test
  void customPriorityOverride() {
    PreToolUseHook hook =
        new PreToolUseHook() {
          @Override
          public HookOutcome.PreToolUse beforeTool(ToolCall call, HookContext ctx) {
            return HookOutcome.cont();
          }

          @Override
          public int priority() {
            return 50;
          }
        };
    assertEquals(50, hook.priority());
  }

  // ── HookContext accessor smoke ────────────────────────────────────────────

  @Test
  void hookContextAccessorsExposeConstructorValues() {
    var t = new CancellationToken();
    Model m = ScriptedModel.newBuilder().build();
    HookContext ctx =
        new HookContext() {
          @Override
          public String sessionId() {
            return "sess-2";
          }

          @Override
          public Principal principal() {
            return new Principal("acme", "alice");
          }

          @Override
          public String runId() {
            return "run-2";
          }

          @Override
          public long turnIndex() {
            return 7;
          }

          @Override
          public CancellationToken cancellation() {
            return t;
          }

          @Override
          public Model model() {
            return m;
          }
        };
    assertEquals("sess-2", ctx.sessionId());
    assertEquals(new Principal("acme", "alice"), ctx.principal());
    assertEquals("run-2", ctx.runId());
    assertEquals(7, ctx.turnIndex());
    assertEquals(t, ctx.cancellation());
    assertEquals(m, ctx.model());
  }
}
