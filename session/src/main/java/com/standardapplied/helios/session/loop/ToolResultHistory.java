/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.loop;

import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.context.TokenCounter;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.AgentSessionImpl;
import com.standardapplied.helios.session.SerializedError;
import com.standardapplied.helios.session.SessionLimits;
import com.standardapplied.helios.session.ToolOutputSpillover;
import com.standardapplied.helios.session.TurnMeter;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Appends one redacted tool result to {@link ConversationHistory}: applies {@link
 * SessionLimits#maxToolResultChars()} middle truncation (with optional {@link ToolOutputSpillover}
 * reference), optionally appends a cache-preserving {@link TurnMeter} tail line on the final tool
 * result of a round, and attaches any multimodal attachments on a follow-up user message.
 *
 * <p>Errors from custom {@link ToolOutputSpillover} or {@link TurnMeter} implementations are
 * isolated identically to {@link ContextCompaction}: any wrapped {@link Error} ends the session via
 * {@link SessionEnding#failWith(Throwable)}, while ordinary {@link RuntimeException}s are logged
 * with redaction and degraded gracefully so the run continues.
 */
final class ToolResultHistory {

  private static final Logger LOGGER = Logger.getLogger(AgentSessionImpl.class.getName());

  private final LoopCollaborators collaborators;
  private final TokenCounter tokenCounter;
  private final int modelContextWindow;
  private final boolean costTracked;
  private final TurnMeter turnMeter;
  private final ToolOutputSpillover spillover;

  ToolResultHistory(
      LoopCollaborators collaborators,
      TokenCounter tokenCounter,
      int modelContextWindow,
      boolean costTracked,
      TurnMeter turnMeter,
      ToolOutputSpillover spillover) {
    this.collaborators = collaborators;
    this.tokenCounter = tokenCounter;
    this.modelContextWindow = modelContextWindow;
    this.costTracked = costTracked;
    this.turnMeter = turnMeter;
    this.spillover = spillover;
  }

  /**
   * Append {@code result} to {@code state}'s history, truncating to {@code limits}, spilling if
   * oversized, and optionally appending a {@link TurnMeter} line after truncation.
   */
  void append(
      SessionState state,
      ToolCall call,
      ToolResult result,
      SessionLimits limits,
      boolean appendMeter) {
    var body = truncateAndSpill(state, call, result.output(), limits.maxToolResultChars());
    var text = appendMeter ? withMeterLine(state, call, body, limits) : body;
    state.history().append(Message.tool(call.id(), call.name(), text));
    if (result.hasAttachments()) {
      var followUp =
          "[tool '"
              + call.name()
              + "' returned "
              + result.attachments().size()
              + " attachment(s) for inspection]";
      state.history().append(Message.user(followUp, result.attachments()));
    }
  }

  private String truncateAndSpill(SessionState state, ToolCall call, String redacted, int max) {
    if (redacted.length() <= max) {
      return redacted;
    }
    var reference = spill(state, call, redacted, max);
    var suffix = reference.map(ref -> "; full output: " + ref.replace("%", "%%")).orElse("");
    var note =
        "\n[output truncated: %d chars cut; the tool result limit is "
            + max
            + " chars"
            + suffix
            + "]\n";
    return Strings.truncatedMiddle(redacted, max, note);
  }

  private Optional<String> spill(SessionState state, ToolCall call, String redacted, int max) {
    if (spillover == ToolOutputSpillover.disabled()) {
      return Optional.empty();
    }
    var context =
        new ToolOutputSpillover.SpillContext(
            state.sessionId(),
            state.runId(),
            state.currentTurnIndex(),
            call.id(),
            call.name(),
            max);
    try {
      var returned = spillover.spill(context, redacted);
      if (returned == null || returned.isEmpty()) {
        return Optional.empty();
      }
      var stripped = returned.orElseThrow().strip();
      if (stripped.isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(collaborators.secrets().redactor().redact(stripped).text());
    } catch (RuntimeException e) {
      if (!state.ending().failWith(e)) {
        LOGGER.log(
            Level.WARNING,
            "tool output spillover threw; continuing without spillover reference",
            SerializedError.redactedForLog(e, collaborators.secrets().redactor()));
      }
      return Optional.empty();
    }
  }

  private String withMeterLine(
      SessionState state, ToolCall call, String body, SessionLimits limits) {
    if (turnMeter == TurnMeter.disabled()) {
      return body;
    }
    var meterLine = formatMeter(state, call, body, limits);
    if (meterLine.isEmpty()) {
      return body;
    }
    var line = meterLine.orElseThrow();
    if (body.isEmpty()) {
      return line;
    }
    return body.endsWith("\n") ? body + line : body + "\n" + line;
  }

  private Optional<String> formatMeter(
      SessionState state, ToolCall call, String body, SessionLimits limits) {
    var contextTokens =
        state.history().tokens(tokenCounter)
            + tokenCounter.count(List.of(Message.tool(call.id(), call.name(), body)));
    var maxContextTokens = ContextCompaction.effectiveMaxContextTokens(limits, modelContextWindow);
    var rawElapsed = state.totals().elapsed();
    var elapsed = rawElapsed.isNegative() ? Duration.ZERO : rawElapsed;
    var snapshot =
        new TurnMeter.Snapshot(
            state.currentTurnIndex(),
            limits.maxTurns(),
            contextTokens,
            maxContextTokens,
            state.totals().usage(),
            costTracked ? Optional.of(state.totals().cost()) : Optional.empty(),
            limits.maxBudgetMicroUsd(),
            elapsed,
            limits.maxWallClock());
    try {
      var formatted = turnMeter.format(snapshot);
      if (formatted == null || formatted.isBlank()) {
        return Optional.empty();
      }
      return Optional.of(collaborators.secrets().redactor().redact(formatted.strip()).text());
    } catch (RuntimeException e) {
      if (!state.ending().failWith(e)) {
        LOGGER.log(
            Level.WARNING,
            "turn meter threw; omitting meter line this turn",
            SerializedError.redactedForLog(e, collaborators.secrets().redactor()));
      }
      return Optional.empty();
    }
  }
}
