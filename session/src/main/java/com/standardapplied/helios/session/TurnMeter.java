/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.CostEstimate;
import com.standardapplied.helios.core.common.Validate;
import com.standardapplied.helios.core.model.Response.Usage;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Formats a compact, cache-preserving telemetry line appended to the final tool-result message of
 * each tool round in conversation history.
 *
 * <p>Unlike mutating the system prompt or injecting a synthetic user message, appending a short
 * line to the end of the round's final tool result keeps the conversation prefix byte-identical
 * across turns so provider prompt caches stay warm. The meter line is appended after {@link
 * SessionLimits#maxToolResultChars()} truncation so it is never cut, and never alters {@link
 * QueryEvent.ToolResult} or {@code PostToolUse} hooks.
 *
 * <p>Opt in through {@link SessionOptions.Builder#withMeter(TurnMeter)}; defaults to {@link
 * #disabled()}.
 */
@FunctionalInterface
public interface TurnMeter {

  /**
   * Format one telemetry line for {@code snapshot}. Returning {@code null} or blank omits the meter
   * line for that round. Any text returned is redacted against the session's {@link
   * com.standardapplied.helios.core.common.SecretRegistry} before entering history.
   *
   * @param snapshot immutable resource snapshot at the end of the tool round; non-null
   * @return formatted meter text, or empty/blank to omit
   */
  String format(Snapshot snapshot);

  /**
   * Returns the shared no-op meter (the default on {@link SessionOptions}). When active, the agent
   * loop appends nothing to tool results and skips snapshot construction.
   *
   * @return disabled meter singleton
   */
  static TurnMeter disabled() {
    return StandardTurnMeter.DISABLED;
  }

  /**
   * Returns the built-in single-line meter showing turn progress, estimated context utilization,
   * cumulative token usage (including prompt-cache reads), optional cost/budget, and elapsed wall
   * clock.
   *
   * <p>Example output: {@code [meter] turn 3/100 | context 12,400 / 180,000 tokens | total in
   * 34,200 (cached 28,000) out 1,950 | $0.0412 / $5.00 | 1.5/60.0 min}. The cost segment is omitted
   * when {@link Snapshot#cost()} is empty (no cost calculator configured).
   *
   * @return standard meter singleton
   */
  static TurnMeter standard() {
    return StandardTurnMeter.STANDARD;
  }

  /**
   * Immutable resource snapshot captured at the end of a tool round.
   *
   * @param turnIndex 1-based index of the current turn; positive
   * @param maxTurns configured {@link SessionLimits#maxTurns()}; positive
   * @param contextTokens estimated tokens of the conversation history including this tool round;
   *     non-negative
   * @param maxContextTokens effective context-token ceiling resolved from {@link
   *     SessionLimits#maxContextTokens()} and the model's context window; positive
   * @param usage cumulative token usage across the run so far; non-null
   * @param cost cumulative cost across the run so far, or empty when no cost calculator is
   *     configured ({@link com.standardapplied.helios.core.common.CostCalculator#ZERO}); non-null
   * @param maxBudgetMicroUsd configured {@link SessionLimits#maxBudgetMicroUsd()}; non-null,
   *     positive when present
   * @param elapsed wall-clock time elapsed since the run started; non-null, non-negative
   * @param maxWallClock configured {@link SessionLimits#maxWallClock()}; non-null, positive
   */
  record Snapshot(
      long turnIndex,
      int maxTurns,
      long contextTokens,
      long maxContextTokens,
      Usage usage,
      Optional<CostEstimate> cost,
      OptionalLong maxBudgetMicroUsd,
      Duration elapsed,
      Duration maxWallClock) {

    /**
     * Canonical constructor.
     *
     * @throws NullPointerException if any reference argument is null
     * @throws IllegalArgumentException if any numeric or duration contract is violated
     */
    public Snapshot {
      if (turnIndex <= 0L) {
        throw new IllegalArgumentException("turnIndex must be positive, got " + turnIndex);
      }
      if (maxTurns <= 0) {
        throw new IllegalArgumentException("maxTurns must be positive, got " + maxTurns);
      }
      if (contextTokens < 0L) {
        throw new IllegalArgumentException(
            "contextTokens must be non-negative, got " + contextTokens);
      }
      if (maxContextTokens <= 0L) {
        throw new IllegalArgumentException(
            "maxContextTokens must be positive, got " + maxContextTokens);
      }
      Objects.requireNonNull(usage, "usage must not be null");
      Objects.requireNonNull(cost, "cost must not be null");
      Objects.requireNonNull(maxBudgetMicroUsd, "maxBudgetMicroUsd must not be null");
      if (maxBudgetMicroUsd.isPresent() && maxBudgetMicroUsd.getAsLong() <= 0L) {
        throw new IllegalArgumentException(
            "maxBudgetMicroUsd must be positive when present, got "
                + maxBudgetMicroUsd.getAsLong());
      }
      Objects.requireNonNull(elapsed, "elapsed must not be null");
      if (elapsed.isNegative()) {
        throw new IllegalArgumentException("elapsed must be non-negative, got " + elapsed);
      }
      Validate.positiveDuration("maxWallClock", maxWallClock);
    }
  }
}
