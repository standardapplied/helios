/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.CostEstimate;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class SessionLimitsTest {

  private static final int MAX_TOOL_RESULT_CHARS = 65_536;

  @Test
  void canonicalConstructorAcceptsValidValues() {
    var l =
        new SessionLimits(
            50,
            OptionalLong.of(12_500_000L),
            Duration.ofMinutes(30),
            Duration.ofSeconds(45),
            Duration.ofSeconds(3),
            32_000L,
            StreamRetryPolicy.defaults(),
            Duration.ofSeconds(7),
            2_048,
            Optional.of(Duration.ofMinutes(5)),
            4);
    assertEquals(50, l.maxTurns());
    assertEquals(OptionalLong.of(12_500_000L), l.maxBudgetMicroUsd());
    assertEquals(Duration.ofMinutes(30), l.maxWallClock());
    assertEquals(Duration.ofSeconds(45), l.toolTimeoutDefault());
    assertEquals(Duration.ofSeconds(3), l.stopGrace());
    assertEquals(32_000L, l.maxContextTokens());
    assertEquals(StreamRetryPolicy.defaults(), l.streamRetryPolicy());
    assertEquals(Duration.ofSeconds(7), l.startTimeout());
    assertEquals(2_048, l.maxToolResultChars());
    assertEquals(Optional.of(Duration.ofMinutes(5)), l.maxToolTimeout());
    assertEquals(Duration.ofMinutes(5), l.effectiveMaxToolTimeout());
    assertEquals(4, l.maxConcurrentToolCalls());
  }

  @Test
  void defaultsExposesExpectedValues() {
    var d = SessionLimits.defaults();
    assertEquals(100, d.maxTurns());
    assertTrue(d.maxBudgetMicroUsd().isEmpty());
    assertEquals(Duration.ofHours(1), d.maxWallClock());
    assertEquals(Duration.ofMinutes(2), d.toolTimeoutDefault());
    assertEquals(Duration.ofSeconds(5), d.stopGrace());
    assertEquals(0L, d.maxContextTokens());
    assertEquals(StreamRetryPolicy.defaults(), d.streamRetryPolicy());
    assertEquals(Duration.ofSeconds(60), d.startTimeout());
    assertEquals(65_536, d.maxToolResultChars());
    assertTrue(d.maxToolTimeout().isEmpty());
    assertEquals(Duration.ofMinutes(2), d.effectiveMaxToolTimeout());
    assertEquals(8, d.maxConcurrentToolCalls());
  }

  @Test
  void defaultsReturnsSameSingleton() {
    assertSame(SessionLimits.defaults(), SessionLimits.defaults());
  }

  // ── maxTurns ──────────────────────────────────────────────────────────────

  @Test
  void maxTurnsZeroRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(0, OptionalLong.empty(), oneHour(), twoMin(), 1_000L));
    assertEquals("maxTurns must be positive, got 0", ex.getMessage());
  }

  @Test
  void maxTurnsNegativeRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(-1, OptionalLong.empty(), oneHour(), twoMin(), 1_000L));
    assertEquals("maxTurns must be positive, got -1", ex.getMessage());
  }

  // ── maxBudgetMicroUsd ─────────────────────────────────────────────────────

  @Test
  void maxBudgetMicroUsdNullOptionalRejected() {
    var ex =
        assertThrows(
            NullPointerException.class, () -> newLimits(1, null, oneHour(), twoMin(), 1_000L));
    assertEquals("maxBudgetMicroUsd must not be null", ex.getMessage());
  }

  @Test
  void maxBudgetMicroUsdZeroRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.of(0L), oneHour(), twoMin(), 1_000L));
    assertTrue(ex.getMessage().startsWith("maxBudgetMicroUsd must be positive when present"));
  }

  @Test
  void maxBudgetMicroUsdNegativeRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.of(-1L), oneHour(), twoMin(), 1_000L));
    assertTrue(ex.getMessage().contains("-1"));
  }

  @Test
  void maxBudgetMicroUsdEmptyAccepted() {
    var l = newLimits(1, OptionalLong.empty(), oneHour(), twoMin(), 1_000L);
    assertFalse(l.maxBudgetMicroUsd().isPresent());
  }

  // ── maxWallClock ──────────────────────────────────────────────────────────

  @Test
  void maxWallClockNullRejected() {
    var ex =
        assertThrows(
            NullPointerException.class,
            () -> newLimits(1, OptionalLong.empty(), null, twoMin(), 1_000L));
    assertEquals("maxWallClock must not be null", ex.getMessage());
  }

  @Test
  void maxWallClockZeroRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.empty(), Duration.ZERO, twoMin(), 1_000L));
    assertTrue(ex.getMessage().startsWith("maxWallClock must be strictly positive"));
  }

  @Test
  void maxWallClockNegativeRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.empty(), Duration.ofSeconds(-1), twoMin(), 1_000L));
    assertTrue(ex.getMessage().startsWith("maxWallClock must be strictly positive"));
  }

  // ── toolTimeoutDefault ────────────────────────────────────────────────────

  @Test
  void toolTimeoutDefaultNullRejected() {
    var ex =
        assertThrows(
            NullPointerException.class,
            () -> newLimits(1, OptionalLong.empty(), oneHour(), null, 1_000L));
    assertEquals("toolTimeoutDefault must not be null", ex.getMessage());
  }

  @Test
  void toolTimeoutDefaultZeroRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.empty(), oneHour(), Duration.ZERO, 1_000L));
    assertTrue(ex.getMessage().startsWith("toolTimeoutDefault must be strictly positive"));
  }

  @Test
  void toolTimeoutDefaultNegativeRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.empty(), oneHour(), Duration.ofMillis(-1), 1_000L));
    assertTrue(ex.getMessage().startsWith("toolTimeoutDefault must be strictly positive"));
  }

  // ── stopGrace ─────────────────────────────────────────────────────────

  @Test
  void stopGraceNullRejected() {
    var b = SessionLimits.newBuilder().withStopGrace(null);
    var ex = assertThrows(NullPointerException.class, b::build);
    assertEquals("stopGrace must not be null", ex.getMessage());
  }

  @Test
  void stopGraceZeroRejected() {
    var b = SessionLimits.newBuilder().withStopGrace(Duration.ZERO);
    var ex = assertThrows(IllegalArgumentException.class, b::build);
    assertEquals("stopGrace must be strictly positive, got PT0S", ex.getMessage());
  }

  @Test
  void stopGraceNegativeRejected() {
    var b = SessionLimits.newBuilder().withStopGrace(Duration.ofMillis(-1));
    var ex = assertThrows(IllegalArgumentException.class, b::build);
    assertEquals("stopGrace must be strictly positive, got PT-0.001S", ex.getMessage());
  }

  // ── maxContextTokens ──────────────────────────────────────────────────────

  @Test
  void maxContextTokensZeroAccepted() {
    var l = newLimits(1, OptionalLong.empty(), oneHour(), twoMin(), 0L);
    assertEquals(0L, l.maxContextTokens());
  }

  @Test
  void maxContextTokensNegativeRejected() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> newLimits(1, OptionalLong.empty(), oneHour(), twoMin(), -5L));
    assertEquals("maxContextTokens must be non-negative, got -5", ex.getMessage());
  }

  // ── Builder ───────────────────────────────────────────────────────────────

  @Test
  void newBuilderStartsAtDefaults() {
    assertEquals(SessionLimits.defaults(), SessionLimits.newBuilder().build());
  }

  @Test
  void builderOverridesEachFieldIndependently() {
    var l =
        SessionLimits.newBuilder()
            .withMaxTurns(10)
            .withMaxBudgetMicroUsd(5 * CostEstimate.MICRO_USD_PER_USD)
            .withMaxWallClock(Duration.ofMinutes(5))
            .withToolTimeoutDefault(Duration.ofSeconds(30))
            .withStopGrace(Duration.ofSeconds(9))
            .withMaxContextTokens(50_000L)
            .withMaxToolResultChars(1_024)
            .build();
    assertEquals(10, l.maxTurns());
    assertEquals(OptionalLong.of(5_000_000L), l.maxBudgetMicroUsd());
    assertEquals(Duration.ofMinutes(5), l.maxWallClock());
    assertEquals(Duration.ofSeconds(30), l.toolTimeoutDefault());
    assertEquals(Duration.ofSeconds(9), l.stopGrace());
    assertEquals(50_000L, l.maxContextTokens());
    assertEquals(1_024, l.maxToolResultChars());
  }

  @Test
  void builderWithoutMaxBudgetClearsBudget() {
    var l = SessionLimits.newBuilder().withMaxBudgetMicroUsd(1_000_000L).withoutMaxBudget().build();
    assertTrue(l.maxBudgetMicroUsd().isEmpty());
  }

  @Test
  void builderRejectsNullOptionalBudget() {
    var b = SessionLimits.newBuilder();
    var ex = assertThrows(NullPointerException.class, () -> b.withMaxBudgetMicroUsd(null));
    assertEquals("maxBudgetMicroUsd must not be null", ex.getMessage());
  }

  @Test
  void toBuilderRoundTripsAllFields() {
    var original =
        SessionLimits.newBuilder()
            .withMaxTurns(7)
            .withMaxBudgetMicroUsd(2_500_000L)
            .withMaxWallClock(Duration.ofMinutes(15))
            .withToolTimeoutDefault(Duration.ofSeconds(20))
            .withStopGrace(Duration.ofSeconds(1))
            .withStartTimeout(Duration.ofSeconds(4))
            .withMaxContextTokens(75_000L)
            .withMaxToolResultChars(4_096)
            .withMaxToolTimeout(Duration.ofMinutes(10))
            .withMaxConcurrentToolCalls(3)
            .build();
    assertEquals(original, original.toBuilder().build());
  }

  // ── helpers ───────────────────────────────────────────────────────────────

  private static SessionLimits newLimits(
      int maxTurns,
      OptionalLong maxBudgetMicroUsd,
      Duration maxWallClock,
      Duration toolTimeoutDefault,
      long maxContextTokens) {
    return new SessionLimits(
        maxTurns,
        maxBudgetMicroUsd,
        maxWallClock,
        toolTimeoutDefault,
        fiveSec(),
        maxContextTokens,
        StreamRetryPolicy.defaults(),
        fiveSec(),
        MAX_TOOL_RESULT_CHARS,
        Optional.empty(),
        8);
  }

  private static Duration oneHour() {
    return Duration.ofHours(1);
  }

  private static Duration twoMin() {
    return Duration.ofMinutes(2);
  }

  private static Duration fiveSec() {
    return Duration.ofSeconds(5);
  }

  // ── streamRetryPolicy ─────────────────────────────────────────────────────

  @Test
  void streamRetryPolicyNullRejected() {
    var ex =
        assertThrows(
            NullPointerException.class,
            () ->
                new SessionLimits(
                    100,
                    OptionalLong.empty(),
                    oneHour(),
                    twoMin(),
                    fiveSec(),
                    1_000L,
                    null,
                    fiveSec(),
                    MAX_TOOL_RESULT_CHARS,
                    Optional.empty(),
                    8));
    assertEquals("streamRetryPolicy must not be null", ex.getMessage());
  }

  @Test
  void builderWithStreamRetryPolicy() {
    var disabled = StreamRetryPolicy.disabled();
    var l = SessionLimits.newBuilder().withStreamRetryPolicy(disabled).build();
    assertEquals(disabled, l.streamRetryPolicy());
  }

  @Test
  void toBuilderPreservesStreamRetryPolicyOverride() {
    var disabled = StreamRetryPolicy.disabled();
    var original = SessionLimits.newBuilder().withStreamRetryPolicy(disabled).build();
    assertEquals(disabled, original.toBuilder().build().streamRetryPolicy());
  }

  // ── startTimeout ──────────────────────────────────────────────────────────

  @Test
  void startTimeoutZeroRejected() {
    var b = SessionLimits.newBuilder().withStartTimeout(Duration.ZERO);
    var ex = assertThrows(IllegalArgumentException.class, b::build);
    assertEquals("startTimeout must be strictly positive, got PT0S", ex.getMessage());
  }

  @Test
  void startTimeoutNullRejected() {
    var b = SessionLimits.newBuilder().withStartTimeout(null);
    var ex = assertThrows(NullPointerException.class, b::build);
    assertEquals("startTimeout must not be null", ex.getMessage());
  }

  // ── maxToolResultChars ───────────────────────────────────────────────────

  @Test
  void maxToolResultCharsBelowTheFloorRejectedByTheConstructor() {
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new SessionLimits(
                    100,
                    OptionalLong.empty(),
                    oneHour(),
                    twoMin(),
                    fiveSec(),
                    1_000L,
                    StreamRetryPolicy.defaults(),
                    fiveSec(),
                    1_023,
                    Optional.empty(),
                    8));
    assertEquals("maxToolResultChars must be at least 1024, got 1023", ex.getMessage());
  }

  @Test
  void maxToolResultCharsBelowTheFloorRejectedByBuild() {
    var b = SessionLimits.newBuilder().withMaxToolResultChars(1_023);
    var ex = assertThrows(IllegalArgumentException.class, b::build);
    assertEquals("maxToolResultChars must be at least 1024, got 1023", ex.getMessage());
  }

  @Test
  void toBuilderCarriesMaxToolResultChars() {
    var original = SessionLimits.newBuilder().withMaxToolResultChars(1_024).build();
    assertEquals(1_024, original.toBuilder().build().maxToolResultChars());
  }

  // ── maxToolTimeout ────────────────────────────────────────────────────────

  @Test
  void maxToolTimeoutNullOptionalRejectedByConstructor() {
    var ex =
        assertThrows(
            NullPointerException.class,
            () ->
                new SessionLimits(
                    100,
                    OptionalLong.empty(),
                    oneHour(),
                    twoMin(),
                    fiveSec(),
                    1_000L,
                    StreamRetryPolicy.defaults(),
                    fiveSec(),
                    MAX_TOOL_RESULT_CHARS,
                    null,
                    8));
    assertEquals("maxToolTimeout must not be null", ex.getMessage());
  }

  @Test
  void maxToolTimeoutBuilderRejectsNullAndAllowsClearing() {
    var b = SessionLimits.newBuilder();
    assertEquals(
        "maxToolTimeout must not be null",
        assertThrows(NullPointerException.class, () -> b.withMaxToolTimeout((Duration) null))
            .getMessage());
    assertEquals(
        "maxToolTimeout must not be null",
        assertThrows(
                NullPointerException.class, () -> b.withMaxToolTimeout((Optional<Duration>) null))
            .getMessage());
    var cleared =
        SessionLimits.newBuilder()
            .withToolTimeoutDefault(Duration.ofSeconds(30))
            .withMaxToolTimeout(Duration.ofMinutes(5))
            .withoutMaxToolTimeout()
            .build();
    assertTrue(cleared.maxToolTimeout().isEmpty());
    assertEquals(Duration.ofSeconds(30), cleared.effectiveMaxToolTimeout());
  }

  @Test
  void maxToolTimeoutZeroNegativeAndBelowDefaultRejected() {
    var zero = SessionLimits.newBuilder().withMaxToolTimeout(Duration.ZERO);
    assertEquals(
        "maxToolTimeout must be strictly positive, got PT0S",
        assertThrows(IllegalArgumentException.class, zero::build).getMessage());
    var negative = SessionLimits.newBuilder().withMaxToolTimeout(Duration.ofSeconds(-1));
    assertEquals(
        "maxToolTimeout must be strictly positive, got PT-1S",
        assertThrows(IllegalArgumentException.class, negative::build).getMessage());
    var belowDefault =
        SessionLimits.newBuilder()
            .withToolTimeoutDefault(Duration.ofMinutes(2))
            .withMaxToolTimeout(Duration.ofSeconds(30));
    assertEquals(
        "maxToolTimeout must be at least toolTimeoutDefault (PT2M), got PT30S",
        assertThrows(IllegalArgumentException.class, belowDefault::build).getMessage());
  }

  @Test
  void maxToolTimeoutEqualToDefaultAccepted() {
    var limits =
        SessionLimits.newBuilder()
            .withToolTimeoutDefault(Duration.ofSeconds(45))
            .withMaxToolTimeout(Duration.ofSeconds(45))
            .build();
    assertEquals(Optional.of(Duration.ofSeconds(45)), limits.maxToolTimeout());
    assertEquals(Duration.ofSeconds(45), limits.effectiveMaxToolTimeout());
  }

  // ── maxConcurrentToolCalls ────────────────────────────────────────────────

  @Test
  void maxConcurrentToolCallsZeroAndNegativeRejected() {
    var zero = SessionLimits.newBuilder().withMaxConcurrentToolCalls(0);
    assertEquals(
        "maxConcurrentToolCalls must be positive, got 0",
        assertThrows(IllegalArgumentException.class, zero::build).getMessage());
    var negative = SessionLimits.newBuilder().withMaxConcurrentToolCalls(-2);
    assertEquals(
        "maxConcurrentToolCalls must be positive, got -2",
        assertThrows(IllegalArgumentException.class, negative::build).getMessage());
  }

  @Test
  void maxConcurrentToolCallsOneAndHigherAcceptedAndPreservedByToBuilder() {
    var serial = SessionLimits.newBuilder().withMaxConcurrentToolCalls(1).build();
    assertEquals(1, serial.maxConcurrentToolCalls());
    assertEquals(1, serial.toBuilder().build().maxConcurrentToolCalls());
    var wide = SessionLimits.newBuilder().withMaxConcurrentToolCalls(16).build();
    assertEquals(16, wide.maxConcurrentToolCalls());
  }

  // ── duration bound ────────────────────────────────────────────────────────

  private static final Duration LONGEST = Duration.ofNanos(Long.MAX_VALUE);

  static Stream<Arguments> durations() {
    return Stream.of(
        duration(
            "maxWallClock", SessionLimits.Builder::withMaxWallClock, SessionLimits::maxWallClock),
        duration(
            "toolTimeoutDefault",
            SessionLimits.Builder::withToolTimeoutDefault,
            SessionLimits::toolTimeoutDefault),
        duration("stopGrace", SessionLimits.Builder::withStopGrace, SessionLimits::stopGrace),
        duration(
            "startTimeout", SessionLimits.Builder::withStartTimeout, SessionLimits::startTimeout),
        duration(
            "maxToolTimeout",
            SessionLimits.Builder::withMaxToolTimeout,
            limits -> limits.maxToolTimeout().orElseThrow()));
  }

  private static Arguments duration(
      String name,
      BiFunction<SessionLimits.Builder, Duration, SessionLimits.Builder> setter,
      Function<SessionLimits, Duration> getter) {
    return Arguments.of(name, setter, getter);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("durations")
  void aDurationOfLongMaxValueNanosecondsIsAccepted(
      String name,
      BiFunction<SessionLimits.Builder, Duration, SessionLimits.Builder> setter,
      Function<SessionLimits, Duration> getter) {
    var limits = setter.apply(SessionLimits.newBuilder(), LONGEST).build();

    assertEquals(LONGEST, getter.apply(limits));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("durations")
  void aDurationBeyondLongMaxValueNanosecondsIsRejected(
      String name,
      BiFunction<SessionLimits.Builder, Duration, SessionLimits.Builder> setter,
      Function<SessionLimits, Duration> getter) {
    var builder = setter.apply(SessionLimits.newBuilder(), LONGEST.plusNanos(1));

    var ex = assertThrows(IllegalArgumentException.class, builder::build);

    assertEquals(
        name
            + " must be at most PT2562047H47M16.854775807S (Long.MAX_VALUE ns), got"
            + " PT2562047H47M16.854775808S",
        ex.getMessage());
  }
}
