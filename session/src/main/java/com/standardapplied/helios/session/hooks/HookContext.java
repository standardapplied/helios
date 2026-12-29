/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.hooks;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.Model;

/**
 * Per-invocation context passed to every {@link Hook} call. Carries the handles a hook may need to
 * make a decision — session id, owning principal, run id, the run's current turn index, the run's
 * cancellation token, and the model itself (for hooks that want to call out for judgment).
 *
 * <h2>Thread-safety</h2>
 *
 * Implementations are immutable; safe to pass to arbitrary hook code without defensive copying.
 */
public interface HookContext {

  /**
   * The session that produced this hook invocation.
   *
   * @return non-blank session id
   */
  String sessionId();

  /**
   * The verified principal ({@code tenant} and {@code subject}) owning the session.
   *
   * @return non-null principal
   */
  Principal principal();

  /**
   * The run of the session that produced this hook invocation.
   *
   * @return non-blank run id
   */
  String runId();

  /**
   * The run's turn index at the moment the hook is firing. For pre-turn hooks this is the index of
   * the turn that is about to start; for post-turn hooks it is the index of the turn that just
   * ended.
   *
   * @return non-negative turn index
   */
  long turnIndex();

  /**
   * The run's cancellation token. Hooks performing long-running work — e.g. a devil's-advocate
   * model call — should poll this at safe points.
   *
   * @return non-null token
   */
  CancellationToken cancellation();

  /**
   * The model the session loop is driving. Hooks may call {@code model.chat(...)} for arbitrary
   * judgment work; the call counts against the session's overall budget.
   *
   * @return non-null model
   */
  Model model();
}
