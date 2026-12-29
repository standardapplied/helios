/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.loop;

import com.standardapplied.helios.core.common.Validate;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.core.tool.ToolContext;
import com.standardapplied.helios.core.tool.ToolOutcome;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.AgentSessionImpl;
import com.standardapplied.helios.session.SessionLimits;
import com.standardapplied.helios.session.tools.ToolBinding;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Tool dispatch surface. The agent loop dispatches each tool call the model emits through {@link
 * #dispatch(ToolCall, CancellationToken, Duration, Duration, Predicate)} (or {@link #launch} for
 * concurrent waves of {@linkplain ToolBinding#concurrencySafe() concurrency-safe} calls); the
 * dispatcher looks the call up in its {@link ToolRegistry} and runs it as a {@link DispatchedCall}
 * on a virtual thread of its own.
 *
 * <p>Unknown tool names return a {@link ToolResult#notFound(String) not-found} result; the agent
 * loop feeds that result back to the model so it can self-correct rather than crash.
 *
 * <p>A call that starts a run of its own, an {@code Agent} call its subagent's child run, runs
 * under that run's limits, which the session's child-limits function gives: its deadline is the
 * run's {@code maxWallClock} plus its {@code stopGrace}, and past it the dispatcher waits the run's
 * {@code stopGrace} for it to stop; if its tool returns by then, what it returned is the call's
 * answer, so an {@code Agent} call answers with its cancelled child's terminal. Every other call
 * runs under the default deadline and stop grace the loop passes. While its tool runs, the call is
 * {@link #callOfThisThread()} on the worker thread.
 *
 * <p>Each call stays linked to its run's cancellation token until its worker ends, so ending the
 * run or closing the session cancels and interrupts every call still running, including one already
 * answered as {@link ToolOutcome.Unknown}. {@link #awaitLiveCalls(long)} waits for them to end.
 *
 * <h2>Thread-safety</h2>
 *
 * Thread-safe: the agent loop may have multiple concurrency-safe calls in flight at once, and
 * {@link #awaitLiveCalls(long)} may run on another thread, since both the live and abandoned call
 * collections are concurrent.
 */
public final class ToolDispatch {

  private static final Logger LOGGER = Logger.getLogger(AgentSessionImpl.class.getName());

  /** The call whose tool runs on the current thread, bound by {@link DispatchedCall}. */
  static final ScopedValue<ToolCall> CALL = ScopedValue.newInstance();

  private final SessionContext sessionContext;
  private final ToolRegistry registry;
  private final Set<DispatchedCall> liveCalls = ConcurrentHashMap.newKeySet();
  private final SessionEnding ending;
  private final Function<ToolCall, Optional<SessionLimits>> childLimits;
  private final Queue<DispatchedCall> abandoned = new ConcurrentLinkedQueue<>();

  /**
   * A dispatcher whose calls all run under the default deadline; {@code ending} records every
   * {@link Error} the work of a call throws.
   */
  public ToolDispatch(SessionContext sessionContext, ToolRegistry registry, SessionEnding ending) {
    this(sessionContext, registry, ending, call -> Optional.empty());
  }

  /**
   * A dispatcher whose call runs under the limits of the run it starts, which {@code childLimits}
   * gives, or under the defaults when it gives none; {@code ending} records every {@link Error} the
   * work of a call throws.
   */
  public ToolDispatch(
      SessionContext sessionContext,
      ToolRegistry registry,
      SessionEnding ending,
      Function<ToolCall, Optional<SessionLimits>> childLimits) {
    this.sessionContext = sessionContext;
    this.registry = registry;
    this.ending = ending;
    this.childLimits = childLimits;
  }

  /**
   * The call whose tool runs on the calling thread, the worker of a dispatched call.
   *
   * @return the call, as dispatched
   * @throws IllegalStateException if no dispatched tool runs on the calling thread
   */
  public static ToolCall callOfThisThread() {
    return CALL.orElseThrow(() -> new IllegalStateException("no tool call runs on this thread"));
  }

  /**
   * The session context this dispatcher stamps on every {@link ToolContext}.
   *
   * @return non-null session context
   */
  public SessionContext sessionContext() {
    return sessionContext;
  }

  /**
   * The bound tool registry.
   *
   * @return non-null registry
   */
  public ToolRegistry registry() {
    return registry;
  }

  /**
   * Wait until {@code deadlineNanos}, a {@link System#nanoTime()} instant, for the work of every
   * call still running to end: the calls whose worker or token cancellation has not ended,
   * including calls answered as {@link ToolOutcome.Unknown}. Waiting cancels nothing; the session
   * ends its calls by cancelling its token first. An interrupt of the waiting thread ends the wait,
   * its interrupt status kept.
   *
   * @param deadlineNanos when to stop waiting
   * @return the calls whose work had not ended when the wait ended, empty when none
   */
  public List<ToolCall> awaitLiveCalls(long deadlineNanos) {
    return List.copyOf(liveCalls).stream()
        .filter(live -> !live.endsBy(deadlineNanos))
        .map(DispatchedCall::call)
        .toList();
  }

  /**
   * Wait as {@link #awaitLiveCalls(long)} does and log a {@code WARNING} for each call still
   * running when the wait ended: never taken for ended, its effects may land later.
   *
   * @param deadlineNanos when to stop waiting
   * @param grace how long the wait was given, for the log
   * @param ended what ended, for the log, such as {@code "session <id>"}
   */
  public void endLiveCalls(long deadlineNanos, Duration grace, String ended) {
    for (var call : awaitLiveCalls(deadlineNanos)) {
      LOGGER.warning(
          () ->
              "tool '"
                  + call.name()
                  + "' (call "
                  + call.id()
                  + ") still runs "
                  + grace
                  + " after "
                  + ended
                  + " ended; its effects may land after the result settled");
    }
  }

  /** Settle every live call's answer as its deadline does, for tests that fire deadlines. */
  public void expireLiveCalls() {
    liveCalls.forEach(DispatchedCall::expire);
  }

  /**
   * Dispatch one tool call and wait for its answer. The call runs on its own cancellation token,
   * linked to {@code cancellation}, under one deadline, from now, that covers the tool's start and
   * run: {@code timeout}, or for a call that starts a run of its own, that run's {@code
   * maxWallClock} plus its {@code stopGrace}; past it, this method waits at most {@code stopGrace},
   * or that run's {@code stopGrace}. A tool not started by the deadline, or before {@code
   * cancellation} fires, never starts. At the deadline the call's token is cancelled and its worker
   * interrupted, and the call is:
   *
   * <ul>
   *   <li>{@link ToolOutcome.TimedOut} if the tool never started or stopped within {@code
   *       stopGrace}, unless the call starts a run of its own and the tool returned a result: that
   *       result;
   *   <li>{@link ToolOutcome.Unknown} if it still runs. Java cannot safely stop arbitrary code, so
   *       it runs on until it ends.
   * </ul>
   *
   * <p>A call is abandoned when this method returns or throws while its work still runs: answered
   * {@link ToolOutcome.Unknown}, or left on {@code cancellation} or on the calling thread's
   * interrupt. While an abandoned call's work has not ended, every new call, of any category, is
   * {@link ToolOutcome.Rejected rejected} by {@code ToolDispatch} at once, its tool never started,
   * with the reason {@code tool '<name>' did not stop; no tool runs until it ends}, so a session
   * leaks at most {@link SessionLimits#maxConcurrentToolCalls()} calls. The call's token is
   * cancelled on a thread of its own, so a callback that blocks or throws holds up neither this
   * method, the session's cancellation nor the interrupt. A tool's {@link Error} is rethrown as
   * itself.
   *
   * @param call the call; non-null
   * @param cancellation the run's cancellation token; non-null
   * @param timeout per-call budget, from now, of a call that starts no run of its own; non-null,
   *     positive
   * @param stopGrace how long to wait for such a call's timed-out tool to stop; non-null, positive
   * @param withheld true for the canonical key of an entry the call must not return, handed to the
   *     tool through its {@link ToolContext}; non-null
   * @return the tool's result, or a framework result on unknown tool, refusal or timeout
   * @throws NullPointerException if any argument is null
   * @throws IllegalArgumentException if {@code timeout} or {@code stopGrace} is not positive
   * @throws Error the error the tool threw
   * @throws CancellationException if {@code cancellation} fires or the calling thread is
   *     interrupted (its interrupt status is kept) before this method returns a result
   */
  public ToolResult dispatch(
      ToolCall call,
      CancellationToken cancellation,
      Duration timeout,
      Duration stopGrace,
      Predicate<String> withheld) {
    return dispatch(call, cancellation, timeout, timeout, stopGrace, withheld);
  }

  /**
   * Dispatch one tool call and wait for its answer, honouring any per-call timeout returned by the
   * binding's {@link ToolBinding#resolveTimeout(ToolCall) timeoutResolver}, clamped to {@code
   * [defaultTimeout, maxTimeout]} so a resolver may extend a call's outer watchdog without ever
   * shrinking it below {@code defaultTimeout}. A call that starts a run of its own ({@code Agent})
   * still runs under its child run's {@code maxWallClock + stopGrace}.
   *
   * @param call the call; non-null
   * @param cancellation the run's cancellation token; non-null
   * @param defaultTimeout per-call budget when the binding requests none; non-null, positive
   * @param maxTimeout upper bound on any per-call timeout requested by the binding; non-null,
   *     positive, at least {@code defaultTimeout}
   * @param stopGrace how long to wait for a timed-out tool to stop; non-null, positive
   * @param withheld true for the canonical key of an entry the call must not return, handed to the
   *     tool through its {@link ToolContext}; non-null
   * @return the tool's result, or a framework result on unknown tool, refusal or timeout
   * @throws NullPointerException if any argument is null, or the binding's timeout resolver returns
   *     null
   * @throws IllegalArgumentException if {@code defaultTimeout}, {@code maxTimeout} or {@code
   *     stopGrace} is not positive, {@code maxTimeout} is shorter than {@code defaultTimeout}, or
   *     the binding's timeout resolver returns a non-positive duration
   * @throws Error the error the tool threw
   * @throws CancellationException if {@code cancellation} fires or the calling thread is
   *     interrupted (its interrupt status is kept) before this method returns a result
   */
  public ToolResult dispatch(
      ToolCall call,
      CancellationToken cancellation,
      Duration defaultTimeout,
      Duration maxTimeout,
      Duration stopGrace,
      Predicate<String> withheld) {
    return launch(call, cancellation, defaultTimeout, maxTimeout, stopGrace, withheld).await();
  }

  /**
   * Validate, look up and start {@code call} on its worker virtual thread without blocking for its
   * answer; callers collect the result through {@link PendingCall#await()}. Captures the current
   * OpenTelemetry {@link io.opentelemetry.context.Context} on the calling thread for the worker.
   */
  PendingCall launch(
      ToolCall call,
      CancellationToken cancellation,
      Duration defaultTimeout,
      Duration maxTimeout,
      Duration stopGrace,
      Predicate<String> withheld) {
    Objects.requireNonNull(call, "call must not be null");
    Objects.requireNonNull(cancellation, "cancellation must not be null");
    Validate.positiveDuration("timeout", defaultTimeout);
    Validate.positiveDuration("maxTimeout", maxTimeout);
    if (maxTimeout.compareTo(defaultTimeout) < 0) {
      throw new IllegalArgumentException(
          "maxTimeout must be at least timeout (" + defaultTimeout + "), got " + maxTimeout);
    }
    Validate.positiveDuration("stopGrace", stopGrace);
    Objects.requireNonNull(withheld, "withheld must not be null");
    cancellation.throwIfCancelled();

    var binding = registry.get(call.name());
    if (binding.isEmpty()) {
      return PendingCall.immediate(ToolResult.notFound(call.name()));
    }
    var stuck = runningAbandoned();
    if (stuck.isPresent()) {
      return PendingCall.immediate(
          ToolResult.rejected(
              ToolDispatch.class.getSimpleName(),
              "tool '"
                  + stuck.orElseThrow().call().name()
                  + "' did not stop; no tool runs until it ends"));
    }
    var found = binding.orElseThrow();
    var own = childLimits.apply(call);
    var effectiveTimeout =
        own.map(limits -> limits.maxWallClock().plus(limits.stopGrace()))
            .orElseGet(() -> resolveTimeout(found, call, defaultTimeout, maxTimeout));
    var dispatched =
        new DispatchedCall(
            found,
            call,
            sessionContext,
            cancellation,
            effectiveTimeout,
            withheld,
            liveCalls,
            abandoned::add,
            ending);
    dispatched.start();
    return PendingCall.running(
        dispatched, own.map(SessionLimits::stopGrace).orElse(stopGrace), own.isPresent());
  }

  private Optional<DispatchedCall> runningAbandoned() {
    abandoned.removeIf(call -> !call.isRunning());
    return Optional.ofNullable(abandoned.peek());
  }

  private static Duration resolveTimeout(
      ToolBinding binding, ToolCall call, Duration defaultTimeout, Duration maxTimeout) {
    return binding
        .resolveTimeout(call)
        .map(
            requested -> {
              if (requested.compareTo(defaultTimeout) < 0) {
                return defaultTimeout;
              }
              return requested.compareTo(maxTimeout) > 0 ? maxTimeout : requested;
            })
        .orElse(defaultTimeout);
  }
}
