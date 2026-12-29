/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.hooks;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.Model;
import java.util.Objects;

/**
 * Concrete {@link HookContext} record. Sessions construct one of these per hook fire, closing over
 * the session's stable references (principal, model, the run's cancellation token) and the per-call
 * values (sessionId, runId, turnIndex).
 *
 * <p>Immutable. Cheap enough to allocate per hook firing rather than caching.
 *
 * @param sessionId the session id
 * @param principal the session's owning principal
 * @param runId the run id
 * @param turnIndex the run's turn index
 * @param cancellation the run's cancellation token
 * @param model the model the loop is driving
 */
public record DefaultHookContext(
    String sessionId,
    Principal principal,
    String runId,
    long turnIndex,
    CancellationToken cancellation,
    Model model)
    implements HookContext {

  /**
   * Canonical constructor.
   *
   * @throws NullPointerException if any argument is null
   * @throws IllegalArgumentException if {@code sessionId} or {@code runId} is blank or {@code
   *     turnIndex} is negative
   */
  public DefaultHookContext {
    Objects.requireNonNull(sessionId, "sessionId must not be null");
    if (Strings.isBlank(sessionId)) {
      throw new IllegalArgumentException("sessionId must not be blank");
    }
    Objects.requireNonNull(principal, "principal must not be null");
    Objects.requireNonNull(runId, "runId must not be null");
    if (Strings.isBlank(runId)) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    if (turnIndex < 0) {
      throw new IllegalArgumentException("turnIndex must be non-negative, got " + turnIndex);
    }
    Objects.requireNonNull(cancellation, "cancellation must not be null");
    Objects.requireNonNull(model, "model must not be null");
  }

  /**
   * Convenience constructor defaulting {@code principal} to {@link Principal#local()}.
   *
   * @param sessionId the session id
   * @param runId the run id
   * @param turnIndex the run's turn index
   * @param cancellation the run's cancellation token
   * @param model the model the loop is driving
   */
  public DefaultHookContext(
      String sessionId, String runId, long turnIndex, CancellationToken cancellation, Model model) {
    this(sessionId, Principal.local(), runId, turnIndex, cancellation, model);
  }
}
