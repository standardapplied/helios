/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.CostEstimate;
import com.standardapplied.helios.core.common.Validate;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The ceilings the agent loop enforces.
 *
 * <p>{@code maxTurns}, {@code maxBudgetMicroUsd} and {@code maxWallClock} apply to each run of the
 * session: every run starts at turn 1, with no spend and a fresh wall clock. Every other limit
 * applies per call, per turn or per session, and {@code stopGrace} bounds both a run's end and the
 * session's close.
 *
 * <p>Eleven orthogonal knobs — turns, dollars, wall-clock, default and maximum per-tool timeout,
 * stop grace, context tokens, stream-retry policy, start timeout, tool result size, and concurrent
 * tool dispatch cap — each mapping to a distinct termination path, recovery, shutdown, history or
 * concurrency behaviour. Limits are immutable for the lifetime of a session; runtime mutation would
 * let a long-running session escape the contract its caller saw at construction.
 *
 * <p>Defaults track Helios production values:
 *
 * <ul>
 *   <li>{@code maxTurns}: 100 — covers any practical multi-step task without sponsoring runaway
 *       loops.
 *   <li>{@code maxBudgetMicroUsd}: unset — opt in only; production deployments typically enforce
 *       budget in the control plane rather than the SDK. A budget needs a cost calculator: {@code
 *       SessionOptions} refuses one with the default {@code CostCalculator.ZERO}.
 *   <li>{@code maxWallClock}: 1 hour — every long-running task we've shipped finished well inside
 *       this window.
 *   <li>{@code toolTimeoutDefault}: 2 minutes — slow enough for compile-and-run flows, fast enough
 *       that a wedged tool doesn't burn the wall-clock budget.
 *   <li>{@code stopGrace}: 5 seconds — how long anything the session cancels is given to stop:
 *       <ul>
 *         <li>a tool call, once timed out, cancelled and interrupted: one that stops in time is
 *             {@link com.standardapplied.helios.core.tool.ToolOutcome.TimedOut}, one that does not
 *             {@link com.standardapplied.helios.core.tool.ToolOutcome.Unknown}, and until it ends
 *             every later tool call of the session is rejected;
 *         <li>a run's end: its tool calls still running, cancelled first, are waited for this long,
 *             then logged as such, and the run's result settles; such a tool's effects may land
 *             after it has;
 *         <li>the whole of the session's close, whose waits share one deadline: for the run in
 *             progress to end; for the tool calls still running to end; for the execution
 *             provider's {@code onSessionEnd} to return. A tool call or {@code onSessionEnd} still
 *             running at the deadline is logged as such and the close moves on, and a step after
 *             one that used the deadline up is not waited for;
 *         <li>a model stream's reader, once the stream is closed: one still reading then is logged
 *             as such and the turn ends without it.
 *       </ul>
 *   <li>{@code maxContextTokens}: {@code 0} — sentinel meaning "auto, resolve from {@code
 *       Model.contextWindow()}". The agent loop picks an effective ceiling by reading the
 *       provider's documented window and subtracting an output-token reservation of 20,000 tokens
 *       or a quarter of the window, whichever is smaller; library users override with an explicit
 *       cap via {@link Builder#withMaxContextTokens(long)} when they want to compact earlier (or
 *       use a tighter cost ceiling). Any positive value is treated as a hard cap and clamped
 *       against the model's actual window to avoid requesting more context than the provider
 *       supports.
 *   <li>{@code streamRetryPolicy}: 3 attempts in all, so at most two waits, 1 s then 4 s
 *       (exponential, ×4, capped at 30 s), ±25% jitter (see {@link StreamRetryPolicy#defaults()}).
 *       The loop retries a turn that failed with {@link
 *       com.standardapplied.helios.core.model.TransientStreamException}: a transport failure, a
 *       408, 429 or 5xx answer to the stream request, or an error event the provider marks
 *       retryable mid-stream. It waits the answer's {@code Retry-After} capped by the back-off's
 *       maximum delay when the answer carried one, the back-off's delay otherwise. On exhaustion
 *       the run ends as {@link ResultMessage.ErrorTransientStream}. Use {@link
 *       StreamRetryPolicy#disabled()} for fail-fast behaviour.
 *   <li>{@code startTimeout}: 60 seconds — how long {@link AgentSession#open} waits for the
 *       execution provider's {@code onSessionStart}, which may fork a sandbox. A start that has not
 *       returned by then, like one the provider refuses, makes {@code open} throw {@link
 *       SessionUnavailableException}; an acceptance that comes later is ended with {@code
 *       onSessionEnd}.
 *   <li>{@code maxToolResultChars}: 65,536 — about 16k tokens at four characters per token, and
 *       above the 50,000-byte stream cap of a bounded process, so one full stream is never cut. A
 *       longer result enters history as its start, a marker stating how much was cut, and its end;
 *       events, hooks and traces keep the whole redacted output.
 *   <li>{@code maxToolTimeout}: unset — fail-safe ceiling on per-call timeouts requested by a tool
 *       binding's timeout resolver (such as {@code Execute}'s {@code timeoutSeconds} argument).
 *       When unset, {@link #effectiveMaxToolTimeout()} equals {@code toolTimeoutDefault}, so no
 *       tool call can extend its own deadline beyond the default; when set, it must be at least
 *       {@code toolTimeoutDefault} and caps any requested per-call timeout.
 *   <li>{@code maxConcurrentToolCalls}: 8 — maximum number of contiguous {@linkplain
 *       com.standardapplied.helios.session.tools.ToolBinding#concurrencySafe() concurrency-safe}
 *       tool calls from one model turn that run in parallel. Hooks ({@code PreToolUse} / {@code
 *       PostToolUse}), permission checks and history appends still execute in exact call order;
 *       non-concurrency-safe calls act as barriers and run alone. Set to {@code 1} to force
 *       strictly serial dispatch of every tool call.
 * </ul>
 *
 * <p>Currency is integer micro-USD (Stripe-style fixed-precision). See {@link CostEstimate} for the
 * rationale. Use {@link CostEstimate#MICRO_USD_PER_USD} to convert between full dollars and
 * micro-USD when wiring a budget.
 *
 * @param maxTurns hard ceiling on a run's turns: each run runs at most this many turns, and ends in
 *     {@link ResultMessage.ErrorMaxTurns} when the last of them would continue; must be positive
 * @param maxBudgetMicroUsd optional spend ceiling in micro-USD; if present, must be strictly
 *     positive, and the session's {@code SessionOptions.costCalculator} must not be {@code
 *     CostCalculator.ZERO}
 * @param maxWallClock wall-clock ceiling from a run's start to its terminal state; must be non-null
 *     and strictly positive
 * @param toolTimeoutDefault default per-tool execution timeout; must be non-null and strictly
 *     positive
 * @param stopGrace how long anything the session cancels is given to stop; must be non-null and
 *     strictly positive
 * @param maxContextTokens soft trigger for context compaction, measured as the input size the
 *     provider reported for the last request plus the {@link
 *     com.standardapplied.helios.core.context.TokenCounter}'s estimate of the messages appended
 *     since, or with no report the estimate of <em>every message in the conversation history so
 *     far</em> — cumulative, never per-turn. Must be non-negative. {@code 0} signals "auto" — the
 *     agent loop resolves an effective ceiling from {@link
 *     com.standardapplied.helios.core.model.Model#contextWindow()}. Any positive value is an
 *     explicit cap clamped against the model's actual window
 * @param streamRetryPolicy how the loop retries a turn that failed with {@link
 *     com.standardapplied.helios.core.model.TransientStreamException}; non-null
 * @param startTimeout how long {@code onSessionStart} is waited for; must be non-null and strictly
 *     positive
 * @param maxToolResultChars the most characters of one tool result's text that enter history; at
 *     least 1,024
 * @param maxToolTimeout optional ceiling on per-call timeouts requested by a tool binding's timeout
 *     resolver; non-null, and when present must be strictly positive, at most {@code
 *     Long.MAX_VALUE} nanoseconds, and at least {@code toolTimeoutDefault}. When empty, {@link
 *     #effectiveMaxToolTimeout()} returns {@code toolTimeoutDefault}
 * @param maxConcurrentToolCalls maximum number of contiguous concurrency-safe tool calls dispatched
 *     in parallel within a single model turn; must be strictly positive ({@code 1} disables
 *     parallel tool dispatch)
 */
public record SessionLimits(
    int maxTurns,
    OptionalLong maxBudgetMicroUsd,
    Duration maxWallClock,
    Duration toolTimeoutDefault,
    Duration stopGrace,
    long maxContextTokens,
    StreamRetryPolicy streamRetryPolicy,
    Duration startTimeout,
    int maxToolResultChars,
    Optional<Duration> maxToolTimeout,
    int maxConcurrentToolCalls) {

  private static final Duration MAX_DURATION = Duration.ofNanos(Long.MAX_VALUE);
  private static final int MIN_TOOL_RESULT_CHARS = 1_024;
  private static final int DEFAULT_MAX_CONCURRENT_TOOL_CALLS = 8;

  private static final SessionLimits DEFAULTS =
      new SessionLimits(
          100,
          OptionalLong.empty(),
          Duration.ofHours(1),
          Duration.ofMinutes(2),
          Duration.ofSeconds(5),
          0L,
          StreamRetryPolicy.defaults(),
          Duration.ofSeconds(60),
          65_536,
          Optional.empty(),
          DEFAULT_MAX_CONCURRENT_TOOL_CALLS);

  /**
   * Canonical constructor.
   *
   * @throws NullPointerException if any non-numeric argument is null
   * @throws IllegalArgumentException if any numeric value violates its positivity contract, or a
   *     duration exceeds {@code Long.MAX_VALUE} nanoseconds (about 292 years)
   */
  public SessionLimits {
    if (maxTurns <= 0) {
      throw new IllegalArgumentException("maxTurns must be positive, got " + maxTurns);
    }
    Objects.requireNonNull(maxBudgetMicroUsd, "maxBudgetMicroUsd must not be null");
    if (maxBudgetMicroUsd.isPresent() && maxBudgetMicroUsd.getAsLong() <= 0L) {
      throw new IllegalArgumentException(
          "maxBudgetMicroUsd must be positive when present, got " + maxBudgetMicroUsd.getAsLong());
    }
    requirePositiveNanos("maxWallClock", maxWallClock);
    requirePositiveNanos("toolTimeoutDefault", toolTimeoutDefault);
    requirePositiveNanos("stopGrace", stopGrace);
    if (maxContextTokens < 0) {
      throw new IllegalArgumentException(
          "maxContextTokens must be non-negative, got " + maxContextTokens);
    }
    Objects.requireNonNull(streamRetryPolicy, "streamRetryPolicy must not be null");
    requirePositiveNanos("startTimeout", startTimeout);
    if (maxToolResultChars < MIN_TOOL_RESULT_CHARS) {
      throw new IllegalArgumentException(
          "maxToolResultChars must be at least "
              + MIN_TOOL_RESULT_CHARS
              + ", got "
              + maxToolResultChars);
    }
    Objects.requireNonNull(maxToolTimeout, "maxToolTimeout must not be null");
    if (maxToolTimeout.isPresent()) {
      var max = maxToolTimeout.orElseThrow();
      requirePositiveNanos("maxToolTimeout", max);
      if (max.compareTo(toolTimeoutDefault) < 0) {
        throw new IllegalArgumentException(
            "maxToolTimeout must be at least toolTimeoutDefault ("
                + toolTimeoutDefault
                + "), got "
                + max);
      }
    }
    if (maxConcurrentToolCalls <= 0) {
      throw new IllegalArgumentException(
          "maxConcurrentToolCalls must be positive, got " + maxConcurrentToolCalls);
    }
  }

  /**
   * The upper bound on any tool call's per-call timeout: {@link #maxToolTimeout()} when set, or
   * {@link #toolTimeoutDefault()} when unset.
   *
   * @return strictly positive duration, always at least {@link #toolTimeoutDefault()}
   */
  public Duration effectiveMaxToolTimeout() {
    return maxToolTimeout.orElse(toolTimeoutDefault);
  }

  private static void requirePositiveNanos(String name, Duration value) {
    if (Validate.positiveDuration(name, value).compareTo(MAX_DURATION) > 0) {
      throw new IllegalArgumentException(
          name + " must be at most " + MAX_DURATION + " (Long.MAX_VALUE ns), got " + value);
    }
  }

  /**
   * Returns the shared default-limits singleton.
   *
   * @return the production defaults documented in the class Javadoc
   */
  public static SessionLimits defaults() {
    return DEFAULTS;
  }

  /**
   * Start building a {@code SessionLimits}. The builder starts at {@link #defaults()}; each {@code
   * with*} setter overrides one field.
   *
   * @return a fresh builder seeded with defaults
   */
  public static Builder newBuilder() {
    return new Builder();
  }

  /**
   * Start a builder seeded with this instance's values. Convenience for callers that want to derive
   * a variant.
   *
   * @return a builder pre-populated from this record
   */
  public Builder toBuilder() {
    return new Builder()
        .withMaxTurns(maxTurns)
        .withMaxBudgetMicroUsd(maxBudgetMicroUsd)
        .withMaxWallClock(maxWallClock)
        .withToolTimeoutDefault(toolTimeoutDefault)
        .withStopGrace(stopGrace)
        .withMaxContextTokens(maxContextTokens)
        .withStreamRetryPolicy(streamRetryPolicy)
        .withStartTimeout(startTimeout)
        .withMaxToolResultChars(maxToolResultChars)
        .withMaxToolTimeout(maxToolTimeout)
        .withMaxConcurrentToolCalls(maxConcurrentToolCalls);
  }

  /** Mutable builder for {@link SessionLimits}. */
  public static final class Builder {

    private int maxTurns = DEFAULTS.maxTurns;
    private OptionalLong maxBudgetMicroUsd = DEFAULTS.maxBudgetMicroUsd;
    private Duration maxWallClock = DEFAULTS.maxWallClock;
    private Duration toolTimeoutDefault = DEFAULTS.toolTimeoutDefault;
    private Duration stopGrace = DEFAULTS.stopGrace;
    private long maxContextTokens = DEFAULTS.maxContextTokens;
    private StreamRetryPolicy streamRetryPolicy = DEFAULTS.streamRetryPolicy;
    private Duration startTimeout = DEFAULTS.startTimeout;
    private int maxToolResultChars = DEFAULTS.maxToolResultChars;
    private Optional<Duration> maxToolTimeout = DEFAULTS.maxToolTimeout;
    private int maxConcurrentToolCalls = DEFAULTS.maxConcurrentToolCalls;

    private Builder() {}

    /**
     * Set the maximum number of agent-loop iterations.
     *
     * @param maxTurns positive
     * @return this builder
     */
    public Builder withMaxTurns(int maxTurns) {
      this.maxTurns = maxTurns;
      return this;
    }

    /**
     * Set the budget ceiling in micro-USD. Use {@link CostEstimate#MICRO_USD_PER_USD} to convert
     * from full dollars: {@code 5 * CostEstimate.MICRO_USD_PER_USD} for a $5 cap.
     *
     * @param maxBudgetMicroUsd positive micro-USD ceiling
     * @return this builder
     */
    public Builder withMaxBudgetMicroUsd(long maxBudgetMicroUsd) {
      this.maxBudgetMicroUsd = OptionalLong.of(maxBudgetMicroUsd);
      return this;
    }

    /**
     * Set or clear the budget ceiling via an {@code OptionalLong}. Useful for {@link #toBuilder()}
     * round-trips.
     *
     * @param maxBudgetMicroUsd non-null optional
     * @return this builder
     * @throws NullPointerException if {@code maxBudgetMicroUsd} is null
     */
    public Builder withMaxBudgetMicroUsd(OptionalLong maxBudgetMicroUsd) {
      this.maxBudgetMicroUsd =
          Objects.requireNonNull(maxBudgetMicroUsd, "maxBudgetMicroUsd must not be null");
      return this;
    }

    /**
     * Clears any budget set before, so the run has no spend ceiling, which is the default and needs
     * no cost calculator.
     *
     * @return this builder
     */
    public Builder withoutMaxBudget() {
      this.maxBudgetMicroUsd = OptionalLong.empty();
      return this;
    }

    /**
     * Sets how long each run may take, from its start to its terminal state, before it ends in
     * {@link ResultMessage.ErrorMaxWallClock}. Defaults to 1 hour; checked by {@link #build()}.
     *
     * @param maxWallClock the ceiling; non-null, strictly positive and at most {@code
     *     Long.MAX_VALUE} nanoseconds
     * @return this builder
     */
    public Builder withMaxWallClock(Duration maxWallClock) {
      this.maxWallClock = maxWallClock;
      return this;
    }

    /**
     * Sets how long each tool call may run, from its dispatch, before its token is cancelled and
     * its thread interrupted. Defaults to 2 minutes; checked by {@link #build()}.
     *
     * @param toolTimeoutDefault the timeout; non-null, strictly positive and at most {@code
     *     Long.MAX_VALUE} nanoseconds
     * @return this builder
     */
    public Builder withToolTimeoutDefault(Duration toolTimeoutDefault) {
      this.toolTimeoutDefault = toolTimeoutDefault;
      return this;
    }

    /**
     * Sets how long anything the session cancels is given to stop: a timed-out tool call before it
     * is {@link com.standardapplied.helios.core.tool.ToolOutcome.Unknown}, a run's end, the whole
     * of the session's close, and a closed model stream's reader. Defaults to 5 seconds; checked by
     * {@link #build()}.
     *
     * @param stopGrace the grace; non-null, strictly positive and at most {@code Long.MAX_VALUE}
     *     nanoseconds
     * @return this builder
     */
    public Builder withStopGrace(Duration stopGrace) {
      this.stopGrace = stopGrace;
      return this;
    }

    /**
     * Set the soft context-compaction trigger in tokens.
     *
     * <p>{@code 0} signals "auto" — the agent loop derives an effective ceiling from {@link
     * com.standardapplied.helios.core.model.Model#contextWindow()} at run time, subtracting a small
     * output-token reservation for the next response. Any positive value is an explicit cap and the
     * loop uses the smaller of the cap and the model's actual window.
     *
     * @param maxContextTokens non-negative token ceiling; {@code 0} means auto
     * @return this builder
     */
    public Builder withMaxContextTokens(long maxContextTokens) {
      this.maxContextTokens = maxContextTokens;
      return this;
    }

    /**
     * Set the stream-retry policy. The loop applies this policy when a turn fails with {@link
     * com.standardapplied.helios.core.model.TransientStreamException}. Pass {@link
     * StreamRetryPolicy#disabled()} to opt out of retry entirely; the loop will then terminate on
     * the first transient failure via {@link ResultMessage.ErrorTransientStream}.
     *
     * @param streamRetryPolicy the policy; non-null
     * @return this builder
     */
    public Builder withStreamRetryPolicy(StreamRetryPolicy streamRetryPolicy) {
      this.streamRetryPolicy = streamRetryPolicy;
      return this;
    }

    /**
     * Set how long {@link AgentSession#open} waits for the execution provider's {@code
     * onSessionStart} before it throws {@link SessionUnavailableException}.
     *
     * @param startTimeout strictly positive
     * @return this builder
     */
    public Builder withStartTimeout(Duration startTimeout) {
      this.startTimeout = startTimeout;
      return this;
    }

    /**
     * Set the most characters of one tool result's text that enter history. A longer result enters
     * history as its start, a marker stating how much was cut, and its end.
     *
     * @param maxToolResultChars at least 1,024
     * @return this builder
     */
    public Builder withMaxToolResultChars(int maxToolResultChars) {
      this.maxToolResultChars = maxToolResultChars;
      return this;
    }

    /**
     * Set the upper bound on per-call timeouts requested by a tool binding's timeout resolver (such
     * as {@code Execute}'s {@code timeoutSeconds} argument). Checked by {@link #build()}: must be
     * strictly positive, at most {@code Long.MAX_VALUE} nanoseconds, and at least {@link
     * #withToolTimeoutDefault(Duration)}.
     *
     * @param maxToolTimeout non-null upper bound
     * @return this builder
     * @throws NullPointerException if {@code maxToolTimeout} is null
     */
    public Builder withMaxToolTimeout(Duration maxToolTimeout) {
      this.maxToolTimeout =
          Optional.of(Objects.requireNonNull(maxToolTimeout, "maxToolTimeout must not be null"));
      return this;
    }

    /**
     * Set or clear the upper bound on per-call timeouts via an {@code Optional}. Useful for {@link
     * #toBuilder()} round-trips.
     *
     * @param maxToolTimeout non-null optional
     * @return this builder
     * @throws NullPointerException if {@code maxToolTimeout} is null
     */
    public Builder withMaxToolTimeout(Optional<Duration> maxToolTimeout) {
      this.maxToolTimeout =
          Objects.requireNonNull(maxToolTimeout, "maxToolTimeout must not be null");
      return this;
    }

    /**
     * Clear any {@code maxToolTimeout} ceiling set before, restoring the fail-safe default where
     * {@link SessionLimits#effectiveMaxToolTimeout()} equals {@link
     * SessionLimits#toolTimeoutDefault()}.
     *
     * @return this builder
     */
    public Builder withoutMaxToolTimeout() {
      this.maxToolTimeout = Optional.empty();
      return this;
    }

    /**
     * Set the maximum number of contiguous concurrency-safe tool calls that may execute in parallel
     * within one model turn. Defaults to {@code 8}; pass {@code 1} to force strictly serial
     * execution of every tool call.
     *
     * @param maxConcurrentToolCalls strictly positive cap
     * @return this builder
     */
    public Builder withMaxConcurrentToolCalls(int maxConcurrentToolCalls) {
      this.maxConcurrentToolCalls = maxConcurrentToolCalls;
      return this;
    }

    /**
     * Builds the immutable record, validating every value set; a builder that was never changed
     * builds limits equal to {@link #defaults()}.
     *
     * @return the limits
     * @throws NullPointerException if a duration, the budget optional, the max-tool-timeout
     *     optional or the stream-retry policy is null
     * @throws IllegalArgumentException if a value breaks the contract its component states on
     *     {@link SessionLimits}
     */
    public SessionLimits build() {
      return new SessionLimits(
          maxTurns,
          maxBudgetMicroUsd,
          maxWallClock,
          toolTimeoutDefault,
          stopGrace,
          maxContextTokens,
          streamRetryPolicy,
          startTimeout,
          maxToolResultChars,
          maxToolTimeout,
          maxConcurrentToolCalls);
    }
  }
}
