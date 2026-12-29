/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.loop;

import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.session.SessionLimits;
import java.util.ArrayDeque;
import java.util.List;

/**
 * Executes one contiguous wave of concurrency-safe tool calls in a sliding window bounded by {@link
 * SessionLimits#maxConcurrentToolCalls()}: plans and launches calls on the loop thread in call
 * order, and drains completions (redaction, {@code PostToolUse} hooks, history append) in strict
 * FIFO order. Any early termination ({@code Stop} hook or host {@link Error}) cancels all unawaited
 * calls still in the window.
 */
final class ToolWave {

  private record Entry(ToolRound.PlannedCall planned, PendingCall pending, boolean isLast) {}

  private final ToolRound round;
  private final SessionState state;
  private final SessionLimits limits;
  private final int concurrency;
  private final ArrayDeque<Entry> queue = new ArrayDeque<>();
  private int active;

  ToolWave(ToolRound round, SessionState state, SessionLimits limits, int concurrency) {
    this.round = round;
    this.state = state;
    this.limits = limits;
    this.concurrency = concurrency;
  }

  /**
   * Run {@code toolCalls.subList(start, end)} concurrently up to {@code concurrency}.
   *
   * @return {@code true} if a hook terminated the run mid-wave
   */
  boolean run(List<ToolCall> toolCalls, int start, int end) {
    var aborted = true;
    try {
      for (var i = start; i < end; i++) {
        if (enqueue(toolCalls.get(i), i == toolCalls.size() - 1) || drainToCapacity()) {
          ToolRound.rethrowHostError(state);
          return true;
        }
      }
      if (drainRemaining()) {
        ToolRound.rethrowHostError(state);
        return true;
      }
      aborted = false;
      return false;
    } finally {
      if (aborted) {
        cancelRemaining();
      }
    }
  }

  private boolean enqueue(ToolCall call, boolean isLast) {
    var planned = round.plan(state, call);
    if (planned.isEmpty()) {
      return true;
    }
    var p = planned.orElseThrow();
    if (p.substitute() != null) {
      return enqueueSubstituted(p, isLast);
    }
    var pending = round.launch(state, p, limits);
    queue.addLast(new Entry(p, pending, isLast));
    if (pending.launched()) {
      active++;
    }
    return false;
  }

  private boolean enqueueSubstituted(ToolRound.PlannedCall planned, boolean isLast) {
    if (queue.isEmpty()) {
      return round.finish(state, planned, planned.substitute(), limits, isLast);
    }
    queue.addLast(new Entry(planned, null, isLast));
    return false;
  }

  private boolean drainToCapacity() {
    while (active >= concurrency || hasReadyHead()) {
      if (drainHead()) {
        return true;
      }
    }
    return false;
  }

  private boolean hasReadyHead() {
    var head = queue.peekFirst();
    return head != null && (head.pending() == null || !head.pending().launched());
  }

  private boolean drainRemaining() {
    while (!queue.isEmpty()) {
      if (drainHead()) {
        return true;
      }
    }
    return false;
  }

  private boolean drainHead() {
    var entry = queue.removeFirst();
    var pending = entry.pending();
    if (pending != null && pending.launched()) {
      active--;
    }
    var raw = round.resolveRaw(state, entry.planned(), pending);
    return round.finish(state, entry.planned(), raw, limits, entry.isLast());
  }

  private void cancelRemaining() {
    for (var entry : queue) {
      if (entry.pending() != null) {
        entry.pending().cancel("round ended");
      }
    }
  }
}
