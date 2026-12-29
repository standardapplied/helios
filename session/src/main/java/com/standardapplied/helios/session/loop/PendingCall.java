/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.loop;

import com.standardapplied.helios.core.tool.ToolResult;
import java.time.Duration;

/**
 * A tool call produced by {@link ToolDispatch#launch}: either an already-settled result (an unknown
 * tool or a call refused while an abandoned call still runs) or a live {@link DispatchedCall}
 * running on its virtual thread. Callers collect the result via {@link #await()} and may abort an
 * unawaited call via {@link #cancel(String)}.
 */
final class PendingCall {

  private final ToolResult immediate;
  private final DispatchedCall dispatched;
  private final Duration stopGrace;
  private final boolean answersLate;

  private PendingCall(
      ToolResult immediate, DispatchedCall dispatched, Duration stopGrace, boolean answersLate) {
    this.immediate = immediate;
    this.dispatched = dispatched;
    this.stopGrace = stopGrace;
    this.answersLate = answersLate;
  }

  static PendingCall immediate(ToolResult result) {
    return new PendingCall(result, null, null, false);
  }

  static PendingCall running(DispatchedCall dispatched, Duration stopGrace, boolean answersLate) {
    return new PendingCall(null, dispatched, stopGrace, answersLate);
  }

  /** Whether this handle started a worker thread that counts toward the concurrency cap. */
  boolean launched() {
    return dispatched != null;
  }

  /** Wait for the call's result, or return the immediate result if no worker was started. */
  ToolResult await() {
    return dispatched == null ? immediate : dispatched.await(stopGrace, answersLate);
  }

  /**
   * Cancel the running call's token, interrupt its worker, and record it as abandoned if still
   * running.
   */
  void cancel(String reason) {
    if (dispatched != null) {
      dispatched.abandon(reason);
    }
  }
}
