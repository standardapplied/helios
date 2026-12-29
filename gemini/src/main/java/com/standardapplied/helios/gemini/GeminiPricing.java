/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */

package com.standardapplied.helios.gemini;

import com.standardapplied.helios.core.common.CostCalculator;
import com.standardapplied.helios.core.common.CostCalculator.Pricing;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Google's published list prices for the models in {@link GeminiModelId}, as a ready-made {@link
 * CostCalculator}. Wire it with {@code
 * SessionOptions.Builder.withCostCalculator(GeminiPricing.calculator())} so {@code
 * ResultMessage.cost()} and {@code SessionLimits.maxBudgetMicroUsd} work without a hand-maintained
 * rate table.
 *
 * <p>Rates are the Standard paid-tier list prices of the Gemini API. Vertex AI, batch, flex and
 * priority tiers differ; build a {@link CostCalculator#staticTable(java.util.Map)} for those.
 * Per-request tool fees (grounding) and context-cache storage are not included. Gemini 3.8 Flash
 * reflects the 2027-01-01 standard paid-tier rates. Prices change without a Helios release; compare
 * {@link #AS_OF} against the pricing page before trusting the numbers for billing.
 *
 * <p>Gemini bills thinking tokens at the output rate and cached prompt tokens at the cached rate.
 * The Gemini provider reports a turn's usage in exactly that shape: its thought tokens are part of
 * {@code Usage.outputTokens()}, and its cached tokens are {@code Usage.cacheReadInputTokens()}, no
 * longer counted in {@code Usage.inputTokens()}, so each token is charged once. Gemini bills only
 * implicit cache reads, so the cache-write rate is zero and no write is ever reported.
 */
public final class GeminiPricing {

  /** The date these rates were last checked against Google's pricing page. */
  public static final LocalDate AS_OF = LocalDate.of(2026, 12, 29);

  private GeminiPricing() {}

  /**
   * A calculator pricing every catalogued model at list price. A model id outside the catalogue
   * throws, matching {@link CostCalculator#staticTable(java.util.Map)}: an unknown rate is a
   * configuration gap, never a price of zero.
   *
   * @return a calculator whose {@code cost} throws {@link IllegalArgumentException} for an id
   *     {@link GeminiModelId#fromId} does not resolve
   */
  public static CostCalculator calculator() {
    return (modelId, usage) -> {
      Objects.requireNonNull(modelId, "modelId must not be null");
      Objects.requireNonNull(usage, "usage must not be null");
      var model = GeminiModelId.fromId(modelId);
      if (model == null) {
        throw new IllegalArgumentException(
            "no price for model '" + modelId + "'; add it to the pricing table");
      }
      return pricing(model).cost(usage);
    };
  }

  /**
   * The list price of one model.
   *
   * @param model the model to price; non-null
   * @return the per-million-token rates in micro-USD, with a cache-write rate of zero
   * @throws NullPointerException if {@code model} is null
   */
  public static Pricing pricing(GeminiModelId model) {
    Objects.requireNonNull(model, "model must not be null");
    return switch (model) {
      case GEMINI_4_ARGON, GEMINI_4_CARBON -> pricing(4_000_000L, 20_000_000L, 200_000L);
      case GEMINI_4_NEON -> pricing(3_000_000L, 15_000_000L, 150_000L);
      case GEMINI_4_HYDROGEN -> pricing(1_500_000L, 7_500_000L, 75_000L);
      case GEMINI_3_8_FLASH -> pricing(1_500_000L, 7_500_000L, 150_000L);
    };
  }

  private static Pricing pricing(long input, long output, long cacheRead) {
    return Pricing.newBuilder()
        .withInputMicroUsdPerMillion(input)
        .withOutputMicroUsdPerMillion(output)
        .withCacheWriteMicroUsdPerMillion(0L)
        .withCacheReadMicroUsdPerMillion(cacheRead)
        .build();
  }
}
