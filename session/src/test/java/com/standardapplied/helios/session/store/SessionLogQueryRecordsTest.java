/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.session.tools.ToolArgs;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class SessionLogQueryRecordsTest {

  private static final Instant T = Instant.parse("2026-10-27T10:00:00Z");

  @Test
  void sessionSummaryValidatesAllFields() {
    var s = new SessionSummary("chat-1", 3L, T, T.plusSeconds(5));
    assertEquals("chat-1", s.sessionId());
    assertEquals(3L, s.lastSeq());

    assertThrows(NullPointerException.class, () -> new SessionSummary(null, 1, T, T));
    assertThrows(IllegalArgumentException.class, () -> new SessionSummary("../bad", 1, T, T));
    assertThrows(IllegalArgumentException.class, () -> new SessionSummary("chat-1", 0, T, T));
    assertThrows(NullPointerException.class, () -> new SessionSummary("chat-1", 1, null, T));
    assertThrows(NullPointerException.class, () -> new SessionSummary("chat-1", 1, T, null));
  }

  @Test
  void sequencedEntryValidatesFields() {
    var entry = new SessionEntry.MessageAdded("run-1", T, Message.user("hi"));
    var se = new SequencedEntry(1L, entry);
    assertEquals(1L, se.seq());
    assertEquals(entry, se.entry());

    assertThrows(IllegalArgumentException.class, () -> new SequencedEntry(0L, entry));
    assertThrows(NullPointerException.class, () -> new SequencedEntry(1L, null));
  }

  @Test
  void sessionSearchHitValidatesFieldsAndHandlesNonMessageOrEmptyContent() {
    var hit = new SessionSearchHit("chat-1", 2L, T, "USER", "hello");
    assertEquals("hello", hit.snippet());

    assertThrows(
        IllegalArgumentException.class, () -> new SessionSearchHit("chat-1", 0, T, "U", ""));
    assertThrows(
        NullPointerException.class, () -> new SessionSearchHit("chat-1", 1, null, "U", ""));
    assertThrows(
        IllegalArgumentException.class, () -> new SessionSearchHit("chat-1", 1, T, "  ", ""));
    assertThrows(
        NullPointerException.class, () -> new SessionSearchHit("chat-1", 1, T, "USER", null));

    var replaced = new SessionEntry.HistoryReplaced("run-1", T, List.of(Message.user("needle")));
    assertTrue(SessionSearchHit.match("chat-1", 1, replaced, "needle").isEmpty());

    var emptyAssistant =
        new SessionEntry.MessageAdded(
            "run-1",
            T,
            Message.assistant("", List.of(new ToolCall("c1", "t", Map.of())), Map.of()));
    assertTrue(SessionSearchHit.match("chat-1", 1, emptyAssistant, "needle").isEmpty());
  }

  @Test
  void staticValidatorsRejectInvalidInputs() {
    assertEquals(5, SessionLogQuery.requireValidLimit(5));
    assertEquals(1L, SessionLogQuery.requireValidFromSeq(1L));
    assertEquals("ok", SessionLogQuery.requireValidQuery("ok"));

    assertThrows(IllegalArgumentException.class, () -> SessionLogQuery.requireValidLimit(0));
    assertThrows(IllegalArgumentException.class, () -> SessionLogQuery.requireValidFromSeq(0));
    assertThrows(NullPointerException.class, () -> SessionLogQuery.requireValidQuery(null));
    assertThrows(IllegalArgumentException.class, () -> SessionLogQuery.requireValidQuery("   "));
    assertEquals(
        Optional.empty(),
        SessionSearchHit.match(
            "chat-1",
            1,
            new SessionEntry.RunEnded("run-1", T, "Cancelled", Optional.empty()),
            "cancelled"));
  }

  @Test
  void toolArgsLongArgHandlesLongBigNumbersAndDefaults() {
    assertEquals(5_000_000_000L, ToolArgs.longArg(Map.of("n", 5_000_000_000L), "n", 1L));
    assertEquals(42L, ToolArgs.longArg(Map.of("n", 42), "n", 1L));
    assertEquals(3L, ToolArgs.longArg(Map.of("n", 3.9), "n", 1L));
    assertEquals(
        9_000_000_000L, ToolArgs.longArg(Map.of("n", BigInteger.valueOf(9_000_000_000L)), "n", 1L));
    assertEquals(
        9_000_000_000L, ToolArgs.longArg(Map.of("n", BigDecimal.valueOf(9_000_000_000L)), "n", 1L));
    assertThrows(
        ArithmeticException.class,
        () ->
            ToolArgs.longArg(
                Map.of("n", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)), "n", 1L));
    assertThrows(
        ArithmeticException.class,
        () ->
            ToolArgs.longArg(
                Map.of("n", BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.ONE)), "n", 1L));
    assertEquals(7L, ToolArgs.longArg(Map.of("n", "bad"), "n", 7L));
    assertEquals(7L, ToolArgs.longArg(Map.of(), "n", 7L));
  }

  @Test
  void excerptAndFormatPreserveSurrogatePairsAndHandleOutputCapsAndMaxSeq() {
    var emoji = "\uD83D\uDE80";
    var text =
        "a".repeat(19)
            + emoji
            + "b".repeat(99)
            + "NEEDLE"
            + "c".repeat(99)
            + emoji
            + "z".repeat(20);
    var hit =
        SessionSearchHit.match(
                "s1", 1, new SessionEntry.MessageAdded("run-1", T, Message.user(text)), "needle")
            .orElseThrow();
    for (var i = 0; i < hit.snippet().length(); i++) {
      var c = hit.snippet().charAt(i);
      if (Character.isHighSurrogate(c)) {
        assertTrue(
            i + 1 < hit.snippet().length()
                && Character.isLowSurrogate(hit.snippet().charAt(i + 1)));
      } else if (Character.isLowSurrogate(c)) {
        assertTrue(i > 0 && Character.isHighSurrogate(hit.snippet().charAt(i - 1)));
      }
    }

    var hits = new ArrayList<SessionSearchHit>();
    for (var i = 1; i <= 200; i++) {
      hits.add(new SessionSearchHit("s1", i, T, "USER", "x".repeat(250)));
    }
    var formattedHits = SessionHistoryFormat.formatHits(hits, new SecretRegistry());
    assertTrue(formattedHits.contains("[truncated: narrow your query or reduce limit]"));

    var maxSeqOut =
        SessionHistoryFormat.formatSlice(
            "s1",
            List.of(
                new SequencedEntry(
                    Long.MAX_VALUE,
                    new SessionEntry.MessageAdded("run-1", T, Message.user("end")))),
            Long.MAX_VALUE,
            true,
            new SecretRegistry());
    assertTrue(maxSeqOut.contains("#" + Long.MAX_VALUE));
    assertTrue(!maxSeqOut.contains("[page limit reached"));
  }
}
