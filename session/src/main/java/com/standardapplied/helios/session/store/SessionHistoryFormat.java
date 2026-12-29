/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.model.ToolCall;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Formats bounded, secret-safe text responses for {@link SessionHistoryTools}. Text is redacted
 * through the session's {@link SecretRegistry} before any length cut so neither leading nor
 * trailing partial secrets survive truncation.
 */
final class SessionHistoryFormat {

  static final int MAX_OUTPUT_CHARS = 32_768;
  static final int MAX_ENTRY_CHARS = 4_000;
  static final int MAX_SNIPPET_CHARS = 240;

  private SessionHistoryFormat() {}

  static String formatSummaries(List<SessionSummary> summaries) {
    if (summaries.isEmpty()) {
      return "No stored sessions found.";
    }
    var out = new StringBuilder();
    for (var summary : summaries) {
      out.append(summary.sessionId())
          .append("\tentries=")
          .append(summary.lastSeq())
          .append("\tcreated=")
          .append(summary.createdAt())
          .append("\tupdated=")
          .append(summary.updatedAt())
          .append('\n');
    }
    return out.toString();
  }

  static String formatHits(List<SessionSearchHit> hits, SecretRegistry secrets) {
    if (hits.isEmpty()) {
      return "No matches found.";
    }
    var out = new StringBuilder();
    var emitted = 0;
    for (var hit : hits) {
      var line =
          hit.sessionId()
              + "#"
              + hit.seq()
              + "\t"
              + hit.at()
              + "\t"
              + hit.role()
              + "\t"
              + cut(hit.snippet(), MAX_SNIPPET_CHARS, secrets)
              + "\n";
      if (emitted > 0 && out.length() + line.length() > MAX_OUTPUT_CHARS) {
        out.append("[truncated: narrow your query or reduce limit]\n");
        break;
      }
      out.append(line);
      emitted++;
    }
    return out.toString();
  }

  static String formatSlice(
      String sessionId,
      List<SequencedEntry> entries,
      long requestedFromSeq,
      boolean hasMore,
      SecretRegistry secrets) {
    if (entries.isEmpty()) {
      return "No entries found for session " + sessionId + " at seq >= " + requestedFromSeq + ".";
    }
    var out = new StringBuilder();
    var emitted = 0;
    long nextSeq = requestedFromSeq;
    var truncatedByChars = false;
    var seqExhausted = false;
    for (var item : entries) {
      var block = formatEntry(item, secrets);
      if (emitted > 0 && out.length() + block.length() > MAX_OUTPUT_CHARS) {
        truncatedByChars = true;
        nextSeq = item.seq();
        break;
      }
      out.append(block);
      emitted++;
      if (item.seq() == Long.MAX_VALUE) {
        seqExhausted = true;
      } else {
        nextSeq = item.seq() + 1;
      }
    }
    if (truncatedByChars) {
      out.append("[truncated: call ")
          .append(SessionHistoryTools.READ_NAME)
          .append(" with fromSeq=")
          .append(nextSeq)
          .append(" to continue]\n");
    } else if (hasMore && !seqExhausted) {
      out.append("[page limit reached: call ")
          .append(SessionHistoryTools.READ_NAME)
          .append(" with fromSeq=")
          .append(nextSeq)
          .append(" to read more]\n");
    }
    return out.toString();
  }

  private static String formatEntry(SequencedEntry item, SecretRegistry secrets) {
    return switch (item.entry()) {
      case SessionEntry.MessageAdded added -> formatMessage(item.seq(), added, secrets);
      case SessionEntry.HistoryReplaced replaced ->
          "#"
              + item.seq()
              + " ["
              + replaced.at()
              + "] HISTORY_REPLACED ("
              + replaced.history().size()
              + " messages)\n";
      case SessionEntry.RunEnded ended -> formatRunEnded(item.seq(), ended, secrets);
    };
  }

  private static String formatMessage(
      long seq, SessionEntry.MessageAdded added, SecretRegistry secrets) {
    var msg = added.message();
    var header = new StringBuilder("#").append(seq).append(" [").append(added.at()).append("] ");
    header.append(msg.role().name());
    if (msg.toolName() != null) {
      header.append(" tool=").append(msg.toolName());
    }
    if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
      var names = msg.toolCalls().stream().map(ToolCall::name).collect(Collectors.joining(", "));
      header.append(" calls=[").append(names).append(']');
    }
    var attachments =
        (msg.inlineFiles() == null ? 0 : msg.inlineFiles().size()) + msg.fileReferences().size();
    if (attachments > 0) {
      header.append(" attachments=").append(attachments);
    }
    var content = msg.content() == null ? "" : cut(msg.content(), MAX_ENTRY_CHARS, secrets);
    if (content.isEmpty()) {
      return header.append('\n').toString();
    }
    return header.append('\n').append(content).append("\n\n").toString();
  }

  private static String formatRunEnded(
      long seq, SessionEntry.RunEnded ended, SecretRegistry secrets) {
    var header =
        "#"
            + seq
            + " ["
            + ended.at()
            + "] RUN_ENDED run="
            + ended.runId()
            + " terminal="
            + ended.terminal();
    if (ended.result().isEmpty() || ended.result().orElseThrow().isEmpty()) {
      return header + "\n";
    }
    return header + "\n" + cut(ended.result().orElseThrow(), MAX_ENTRY_CHARS, secrets) + "\n\n";
  }

  static String cut(String text, int limit, SecretRegistry secrets) {
    var safe = secrets.redactor().redact(text).text();
    return Strings.truncated(safe, limit, " [truncated %d chars]");
  }
}
