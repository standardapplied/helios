/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.loop;

import com.standardapplied.helios.core.context.TokenCounter;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.ToolOutcome;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.QueryEvent;
import com.standardapplied.helios.session.SessionLimits;
import com.standardapplied.helios.session.ToolOutputSpillover;
import com.standardapplied.helios.session.TurnMeter;
import com.standardapplied.helios.session.hooks.HookOutcome;
import com.standardapplied.helios.session.hooks.HookPhase;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.tools.ToolBinding;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Predicate;

/**
 * Runs the tool calls of one model turn: runs the {@code PreToolUse} chain, authorizes the call it
 * leaves through {@link ToolAuthorization}, dispatches that exact call through {@link
 * ToolDispatch}, fires {@code PostToolUse}, and appends each result to the history in exact call
 * order. No hook runs between authorization and dispatch, so the call that was authorized is the
 * call that runs.
 *
 * <p>Contiguous calls whose {@link ToolBinding#concurrencySafe()} is {@code true} run in parallel
 * waves bounded by {@link SessionLimits#maxConcurrentToolCalls()}: {@code PreToolUse} hooks and
 * authorization run serially on the loop thread in call order, admitted calls launch concurrently
 * on virtual threads (each capturing its own OpenTelemetry tool span), and {@code ToolResult}
 * events, {@code PostToolUse} hooks and history appends still complete in deterministic call order.
 * Non-concurrency-safe calls (or any call when {@code maxConcurrentToolCalls == 1}) act as barriers
 * and run alone. If a hook stops the run or a tool throws a host {@link Error}, unawaited calls in
 * the active wave are cancelled immediately.
 *
 * <p>Each result's output, whether a tool produced it or the round substituted it, is redacted once
 * against the session's secret registry before its {@link QueryEvent.ToolResult} is emitted, so the
 * event, {@code PostToolUse} hooks and the history all see the redacted text. A substituted
 * result's event also counts what was redacted from its reason. A {@code MutateResult} output is
 * new text and is redacted the same way. The event and the hooks see the whole redacted output; the
 * copy that enters history is cut to {@link SessionLimits#maxToolResultChars()}, after redaction,
 * so a secret the cut falls across is never partly shown.
 *
 * <p>The call each {@link QueryEvent.ToolUse}, {@link QueryEvent.ToolMutated}, {@link
 * QueryEvent.ToolBlocked} and {@link QueryEvent.ToolResult} carries, and a {@code ToolMutated}'s
 * arguments, are {@linkplain RedactedArguments redacted} for the event alone; the call that is
 * authorized, dispatched, passed to hooks and appended to the history keeps its arguments.
 *
 * <p>An {@link Error} a tool threw leaves the round as itself and ends the session; no later call
 * of the round runs.
 *
 * <ul>
 *   <li><b>PreToolUse</b>: each {@code MutateArgs} of the chain emits {@link
 *       QueryEvent.ToolMutated}; {@code Block} emits {@link QueryEvent.ToolBlocked} and substitutes
 *       a {@link ToolResult#rejected rejected} result; {@code Inject} queues a synthetic user
 *       message and substitutes a rejected result; {@code Stop} terminates; with none of the three,
 *       the final call goes to authorization.
 *   <li><b>Authorization</b>: the call's path argument is canonicalised and the canonical call
 *       authorised; a refusal emits {@link QueryEvent.ToolBlocked} and substitutes a rejected
 *       result by {@link Permission#NAME}; an admitted call emits {@link QueryEvent.ToolUse} with
 *       the canonical call, which is dispatched with what its policy withholds and which {@code
 *       PostToolUse} hooks and the {@link QueryEvent.ToolResult} see. A call naming no registered
 *       tool skips the stage, and dispatch answers it {@code NotFound}; the round replaces that
 *       answer with one naming up to three of the tools offered on this turn ({@link
 *       ToolRegistry#visible}) closest to the called name ({@link ToolNameSuggestions}), before it
 *       is redacted and emitted. A refusal's reason and a hook's {@code Block} reason go through
 *       {@link RedactedReason}.
 *   <li><b>PostToolUse</b>: {@code MutateResult} rewrites the tool result's output and keeps its
 *       outcome, since a hook changes what the model reads, not what happened; {@code Inject}
 *       queues a synthetic user message; {@code Stop} appends the result and terminates.
 * </ul>
 */
final class ToolRound {

  /**
   * The call to run after {@code PreToolUse}, the result standing in for its dispatch, and what was
   * redacted from that result's reason.
   */
  record PlannedCall(
      ToolCall call,
      ToolResult substitute,
      Map<String, Integer> redactions,
      Predicate<String> withheld) {}

  private final LoopCollaborators collaborators;
  private final EventEmitter emitter;
  private final HookEffects effects;
  private final ToolResultHistory resultHistory;

  ToolRound(LoopCollaborators collaborators, EventEmitter emitter, HookEffects effects) {
    this(
        collaborators,
        emitter,
        effects,
        new ToolResultHistory(
            collaborators,
            TokenCounter.charBased(),
            0,
            false,
            TurnMeter.disabled(),
            ToolOutputSpillover.disabled()));
  }

  ToolRound(
      LoopCollaborators collaborators,
      EventEmitter emitter,
      HookEffects effects,
      ToolResultHistory resultHistory) {
    this.collaborators = collaborators;
    this.emitter = emitter;
    this.effects = effects;
    this.resultHistory = resultHistory;
  }

  /**
   * Run every call, executing contiguous concurrency-safe runs in parallel up to {@link
   * SessionLimits#maxConcurrentToolCalls()} while completing hooks and history in call order.
   *
   * @return {@code true} if a hook terminated the session mid-round
   */
  boolean run(SessionState state, List<ToolCall> toolCalls, SessionLimits limits) {
    var concurrency = limits.maxConcurrentToolCalls();
    var i = 0;
    while (i < toolCalls.size()) {
      var call = toolCalls.get(i);
      if (concurrency <= 1 || !isConcurrencySafe(call)) {
        if (runOne(state, call, limits, i == toolCalls.size() - 1)) {
          return true;
        }
        i++;
        continue;
      }
      var end = i + 1;
      while (end < toolCalls.size() && isConcurrencySafe(toolCalls.get(end))) {
        end++;
      }
      var stopped =
          end - i == 1
              ? runOne(state, call, limits, end == toolCalls.size())
              : new ToolWave(this, state, limits, concurrency).run(toolCalls, i, end);
      if (stopped) {
        return true;
      }
      i = end;
    }
    return false;
  }

  private boolean isConcurrencySafe(ToolCall call) {
    return collaborators
        .toolDispatch()
        .registry()
        .get(call.name())
        .map(ToolBinding::concurrencySafe)
        .orElse(false);
  }

  private boolean runOne(SessionState state, ToolCall call, SessionLimits limits, boolean isLast) {
    var planned = plan(state, call);
    if (planned.isEmpty()) {
      return true;
    }
    var p = planned.orElseThrow();
    var pending = p.substitute() == null ? launch(state, p, limits) : null;
    return finish(state, p, resolveRaw(state, p, pending), limits, isLast);
  }

  Optional<PlannedCall> plan(SessionState state, ToolCall call) {
    rethrowHostError(state);
    var chain = collaborators.hooks().firePreToolUse(call, collaborators.hookContext(state));
    emitMutations(state, call, chain.mutations());
    var finalCall = chain.call();
    var hookName = chain.decision().firingHookName();
    return switch (chain.decision().outcome()) {
      case HookOutcome.Stop stop -> {
        effects.stop(state, hookName, HookPhase.PRE_TOOL_USE, stop);
        yield Optional.empty();
      }
      case HookOutcome.Block block -> {
        emitter.emitHookFired(state, hookName, HookPhase.PRE_TOOL_USE, block);
        yield Optional.of(block(state, finalCall, hookName, block.reason()));
      }
      case HookOutcome.Inject inject -> {
        effects.inject(state, hookName, HookPhase.PRE_TOOL_USE, inject);
        yield Optional.of(
            new PlannedCall(
                finalCall,
                ToolResult.rejected(hookName, "hook injected a user message"),
                Map.of(),
                ToolAuthorization.NOTHING_WITHHELD));
      }
      case HookOutcome.Continue _, HookOutcome.MutateArgs _ ->
          Optional.of(authorize(state, finalCall));
    };
  }

  /**
   * Redact {@code raw}'s output, emit its {@link QueryEvent.ToolResult} counting {@code earlier}
   * redactions too, return it redacted.
   */
  private ToolResult emitRedacted(
      SessionState state, ToolCall call, ToolResult raw, Map<String, Integer> earlier) {
    var redaction = collaborators.secrets().redactor().redact(raw.output());
    var result = raw.withOutput(redaction.text());
    var counts = new LinkedHashMap<>(earlier);
    redaction.counts().forEach((name, count) -> counts.merge(name, count, Integer::sum));
    emitter.emit(
        state,
        new QueryEvent.ToolResult(
            state.sessionId(),
            state.runId(),
            state.currentTurnIndex(),
            collaborators.clock().instant(),
            RedactedArguments.of(call, collaborators.secrets()),
            result,
            counts));
    return result;
  }

  /**
   * Announce each argument mutation of the {@code PreToolUse} chain, in order: a {@link
   * QueryEvent.HookFired} and a {@link QueryEvent.ToolMutated} from the call as the hooks before
   * left it.
   */
  private void emitMutations(
      SessionState state, ToolCall call, List<HookDecision<HookOutcome.MutateArgs>> mutations) {
    var before = call;
    for (var mutation : mutations) {
      var args = mutation.outcome().args();
      emitter.emitHookFired(
          state, mutation.firingHookName(), HookPhase.PRE_TOOL_USE, mutation.outcome());
      var shownBefore = RedactedArguments.of(before, collaborators.secrets());
      emitter.emit(
          state,
          new QueryEvent.ToolMutated(
              state.sessionId(),
              state.runId(),
              state.currentTurnIndex(),
              collaborators.clock().instant(),
              shownBefore,
              mutation.firingHookName(),
              shownBefore.arguments(),
              RedactedArguments.of(args, collaborators.secrets())));
      before = new ToolCall(before.id(), before.name(), args);
    }
  }

  /**
   * Run the mandatory permission stage on the final call: a refusal is blocked {@link
   * Permission#NAME by the permission policy}; an admitted call is announced by its {@link
   * QueryEvent.ToolUse}.
   */
  private PlannedCall authorize(SessionState state, ToolCall call) {
    var verdict =
        ToolAuthorization.admit(
            collaborators.toolDispatch().registry(),
            collaborators.authorization(),
            collaborators.permission(),
            collaborators.secrets(),
            call);
    rethrowHostError(state);
    return switch (verdict) {
      case ToolAuthorization.Refused refused ->
          block(state, call, Permission.NAME, refused.reason());
      case ToolAuthorization.Admitted admitted -> {
        emitter.emit(
            state,
            new QueryEvent.ToolUse(
                state.sessionId(),
                state.runId(),
                state.currentTurnIndex(),
                collaborators.clock().instant(),
                RedactedArguments.of(admitted.call(), collaborators.secrets())));
        yield new PlannedCall(admitted.call(), null, Map.of(), admitted.withheld());
      }
    };
  }

  private PlannedCall block(SessionState state, ToolCall call, String by, String reason) {
    var redacted = RedactedReason.of(reason, collaborators.secrets());
    var text = redacted.text();
    emitter.emit(
        state,
        new QueryEvent.ToolBlocked(
            state.sessionId(),
            state.runId(),
            state.currentTurnIndex(),
            collaborators.clock().instant(),
            RedactedArguments.of(call, collaborators.secrets()),
            by,
            text));
    return new PlannedCall(
        call, ToolResult.rejected(by, text), redacted.counts(), ToolAuthorization.NOTHING_WITHHELD);
  }

  PendingCall launch(SessionState state, PlannedCall planned, SessionLimits limits) {
    try (var scope = collaborators.spans().toolCall(state, planned.call()).makeCurrent()) {
      return collaborators
          .toolDispatch()
          .launch(
              planned.call(),
              state.cancellation(),
              limits.toolTimeoutDefault(),
              limits.effectiveMaxToolTimeout(),
              limits.stopGrace(),
              planned.withheld());
    } catch (CancellationException e) {
      return PendingCall.immediate(cancelledResult(state, planned.call(), e));
    } catch (RuntimeException e) {
      return PendingCall.immediate(ToolResult.threw(planned.call().name(), e));
    }
  }

  ToolResult resolveRaw(SessionState state, PlannedCall planned, PendingCall pending) {
    if (pending == null) {
      return planned.substitute();
    }
    var call = planned.call();
    ToolResult result;
    try {
      result = pending.await();
    } catch (CancellationException e) {
      result = cancelledResult(state, call, e);
    } catch (RuntimeException e) {
      result = ToolResult.threw(call.name(), e);
    }
    return suggestingOffered(state, call, result);
  }

  static void rethrowHostError(SessionState state) {
    var hostError = state.ending().first();
    if (hostError.isPresent()) {
      throw hostError.orElseThrow();
    }
  }

  private static ToolResult cancelledResult(
      SessionState state, ToolCall call, CancellationException e) {
    rethrowHostError(state);
    return ToolResult.threw(call.name(), e);
  }

  /**
   * {@code result}, or for a call naming no registered tool, its not-found result naming the
   * closest tools offered on this turn. A registered tool's result is kept as it is, even a {@code
   * NotFound} it returned itself, and runs no visibility predicate.
   */
  private ToolResult suggestingOffered(SessionState state, ToolCall call, ToolResult result) {
    var registry = collaborators.toolDispatch().registry();
    if (!(result.outcome() instanceof ToolOutcome.NotFound)
        || registry.get(call.name()).isPresent()) {
      return result;
    }
    var offered = registry.visible(state).stream().map(ToolBinding::name).toList();
    return ToolResult.notFound(call.name(), ToolNameSuggestions.closest(call.name(), offered));
  }

  /**
   * Emit {@code raw} redacted and apply the {@code PostToolUse} hooks to it; returns {@code true}
   * when a hook stopped the session.
   */
  boolean finish(
      SessionState state,
      PlannedCall planned,
      ToolResult raw,
      SessionLimits limits,
      boolean isLast) {
    rethrowHostError(state);
    var call = planned.call();
    var result = emitRedacted(state, call, raw, planned.redactions());
    var decision =
        collaborators.hooks().firePostToolUse(call, result, collaborators.hookContext(state));
    var hookName = decision.firingHookName();
    var kept = result;
    switch (decision.outcome()) {
      case HookOutcome.MutateResult mutate ->
          kept = mutateResult(state, call, result, hookName, mutate);
      case HookOutcome.Inject inject ->
          effects.inject(state, hookName, HookPhase.POST_TOOL_USE, inject);
      case HookOutcome.Stop stop -> {
        emitter.emitHookFired(state, hookName, HookPhase.POST_TOOL_USE, stop);
        resultHistory.append(state, call, result, limits, false);
        state.setTerminal(StopClassifier.success(state, stop.result()));
        return true;
      }
      case HookOutcome.Continue _ -> {}
    }
    resultHistory.append(state, call, kept, limits, isLast);
    return false;
  }

  private ToolResult mutateResult(
      SessionState state,
      ToolCall call,
      ToolResult result,
      String hookName,
      HookOutcome.MutateResult mutate) {
    emitter.emitHookFired(state, hookName, HookPhase.POST_TOOL_USE, mutate);
    return emitRedacted(state, call, result.withOutput(mutate.output()), Map.of());
  }
}
