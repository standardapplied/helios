/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.CostEstimate;
import java.util.Locale;
import java.util.Objects;

/** Built-in {@link TurnMeter} singletons and formatting logic. */
final class StandardTurnMeter {

  private static final double MILLIS_PER_MINUTE = 60_000.0;
  private static final long MICRO_USD_PER_CENT = 10_000L;

  static final TurnMeter DISABLED = snapshot -> "";
  static final TurnMeter STANDARD = StandardTurnMeter::formatStandard;

  private StandardTurnMeter() {}

  private static String formatStandard(TurnMeter.Snapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot must not be null");
    var usage = snapshot.usage();
    var totalIn =
        (long) usage.inputTokens()
            + usage.cacheCreationInputTokens()
            + usage.cacheReadInputTokens();
    var sb = new StringBuilder(128);
    sb.append(
        String.format(
            Locale.ROOT,
            "[meter] turn %d/%d | context %,d / %,d tokens | total in %,d (cached %,d) out %,d",
            snapshot.turnIndex(),
            snapshot.maxTurns(),
            snapshot.contextTokens(),
            snapshot.maxContextTokens(),
            totalIn,
            usage.cacheReadInputTokens(),
            usage.outputTokens()));
    snapshot
        .cost()
        .ifPresent(
            estimate -> {
              sb.append(" | ").append(formatUsd(estimate.microUsd(), false));
              snapshot
                  .maxBudgetMicroUsd()
                  .ifPresent(
                      cap ->
                          sb.append(" / ").append(formatUsd(cap, cap % MICRO_USD_PER_CENT == 0)));
            });
    var elapsedMin = snapshot.elapsed().toMillis() / MILLIS_PER_MINUTE;
    var maxMin = snapshot.maxWallClock().toMillis() / MILLIS_PER_MINUTE;
    sb.append(String.format(Locale.ROOT, " | %.1f/%.1f min", elapsedMin, maxMin));
    return sb.toString();
  }

  private static String formatUsd(long microUsd, boolean centsOnly) {
    var usd = (double) microUsd / CostEstimate.MICRO_USD_PER_USD;
    return String.format(Locale.ROOT, centsOnly ? "$%.2f" : "$%.4f", usd);
  }
}
