/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.core.tool;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.model.CancellationToken;
import java.time.Clock;
import java.time.InstantSource;
import java.util.Objects;

/**
 * Per-session metadata threaded through dispatch surfaces — tool executors, execution providers,
 * lifecycle hooks. Carries the stable session identifier, the verified owning {@link Principal},
 * the session's cooperative cancellation token, the clock the session uses for timestamps, and the
 * session's secret registry.
 *
 * <p>Lives in {@code core.tool} (alongside {@link ToolContext}) because it's needed by both the
 * session module (lifecycle hooks, agent loop) and the core tool surface — the tool surface must
 * not depend on the session module.
 *
 * <p>Implementations that pool per-session state (e.g. a container execution provider that
 * maintains one persistent sandbox per session) key off both {@link #principal()} and {@link
 * #sessionId()} so distinct principals sharing a session id never collide. Implementations that
 * need to release resources on session shutdown register a {@link CancellationToken#onCancel}
 * callback against {@link #cancellation()} or implement the lifecycle hook surface.
 *
 * @param sessionId stable, non-blank session identifier; the same value carried on every {@link
 *     ToolContext} and {@code ResultMessage} produced by the session
 * @param principal the verified identity ({@code tenant} and {@code subject}) the session acts as;
 *     non-null
 * @param cancellation the session-scoped cancellation token. Fires when the agent loop is asked to
 *     stop (user-initiated, timeout, budget) so per-session resources can clean up. Non-null
 * @param clock the time source the session uses for event timestamps and elapsed-time measurements.
 *     Tests pass one they advance by hand. Non-null
 * @param secrets the registry the session redacts tool output and error text against. A component
 *     that cuts tool output at a size cap trims a partial secret off the cut through it. Non-null
 */
public record SessionContext(
    String sessionId,
    Principal principal,
    CancellationToken cancellation,
    InstantSource clock,
    SecretRegistry secrets) {

  private static final InstantSource SYSTEM_CLOCK = Clock.systemUTC();

  /**
   * Canonical constructor.
   *
   * @throws NullPointerException if any argument is null
   * @throws IllegalArgumentException if {@code sessionId} is blank
   */
  public SessionContext {
    Objects.requireNonNull(sessionId, "sessionId must not be null");
    if (Strings.isBlank(sessionId)) {
      throw new IllegalArgumentException("sessionId must not be blank");
    }
    Objects.requireNonNull(principal, "principal must not be null");
    Objects.requireNonNull(cancellation, "cancellation must not be null");
    Objects.requireNonNull(clock, "clock must not be null");
    Objects.requireNonNull(secrets, "secrets must not be null");
  }

  /**
   * Build a context for tests or direct library use, with {@link Principal#local()}, a fresh
   * never-cancelled token, the system UTC clock and a new empty secret registry.
   *
   * @param sessionId non-blank session id
   * @return a fresh context
   * @throws NullPointerException if {@code sessionId} is null
   * @throws IllegalArgumentException if {@code sessionId} is blank
   */
  public static SessionContext forTesting(String sessionId) {
    return forTesting(sessionId, Principal.local());
  }

  /**
   * Build a context for tests or direct library use under {@code principal}, with a fresh
   * never-cancelled token, the system UTC clock and a new empty secret registry.
   *
   * @param sessionId non-blank session id
   * @param principal session owner; non-null
   * @return a fresh context
   * @throws NullPointerException if {@code sessionId} or {@code principal} is null
   * @throws IllegalArgumentException if {@code sessionId} is blank
   */
  public static SessionContext forTesting(String sessionId, Principal principal) {
    return new SessionContext(
        sessionId, principal, new CancellationToken(), SYSTEM_CLOCK, new SecretRegistry());
  }
}
