/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Validate;
import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;

/**
 * One matching {@link SessionEntry.MessageAdded} entry returned by {@link SessionLogQuery#search}.
 *
 * @param sessionId the session holding the match; valid per {@link SessionStore#requireValidId}
 * @param seq 1-based sequence number of the matching entry; at least {@code 1}
 * @param at timestamp when the entry was written; non-null
 * @param role message role name (e.g. {@code USER}, {@code ASSISTANT}, {@code TOOL}); non-blank
 * @param snippet bounded single-line excerpt around the first match; non-null
 */
public record SessionSearchHit(
    String sessionId, long seq, Instant at, String role, String snippet) {

  private static final int SNIPPET_RADIUS = 100;

  /**
   * Canonical ordering: most recent entry first, tie-broken by {@code sessionId} ascending and then
   * {@code seq} descending.
   */
  public static final Comparator<SessionSearchHit> RECENT_FIRST =
      Comparator.comparing(SessionSearchHit::at)
          .reversed()
          .thenComparing(SessionSearchHit::sessionId)
          .thenComparing(Comparator.comparingLong(SessionSearchHit::seq).reversed());

  /**
   * Validates the search hit components.
   *
   * @throws NullPointerException if a reference component is null
   * @throws IllegalArgumentException if {@code sessionId} is invalid, {@code seq} is less than
   *     {@code 1}, or {@code role} is blank
   */
  public SessionSearchHit {
    SessionStore.requireValidId(sessionId);
    if (seq < 1) {
      throw new IllegalArgumentException("seq must be at least 1, got " + seq);
    }
    Objects.requireNonNull(at, "at must not be null");
    Validate.notBlank("role", role);
    Objects.requireNonNull(snippet, "snippet must not be null");
  }

  /**
   * Match {@code entry} against {@code query} (case-insensitive substring match over {@link
   * SessionEntry.MessageAdded} message text) and build a bounded snippet when matched. Non-message
   * entries ({@code HistoryReplaced}, {@code RunEnded}) never match so search results stay free of
   * duplicate compacted copies.
   *
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @param seq 1-based sequence number of {@code entry}; at least {@code 1}
   * @param entry the candidate entry; non-null
   * @param query non-blank substring to match
   * @return the hit if {@code entry} matched, empty otherwise
   * @throws NullPointerException if {@code sessionId}, {@code entry}, or {@code query} is null
   * @throws IllegalArgumentException if {@code sessionId} is invalid, {@code seq} is less than
   *     {@code 1}, or {@code query} is blank
   */
  public static Optional<SessionSearchHit> match(
      String sessionId, long seq, SessionEntry entry, String query) {
    SessionStore.requireValidId(sessionId);
    SessionLogQuery.requireValidFromSeq(seq);
    Objects.requireNonNull(entry, "entry must not be null");
    SessionLogQuery.requireValidQuery(query);
    if (!(entry instanceof SessionEntry.MessageAdded added)) {
      return Optional.empty();
    }
    return matchText(
        sessionId,
        seq,
        added.at(),
        added.message().role().name(),
        added.message().content(),
        query);
  }

  static Optional<SessionSearchHit> matchText(
      String sessionId, long seq, Instant at, String role, String content, String query) {
    if (content == null || content.isEmpty()) {
      return Optional.empty();
    }
    var index = indexOfIgnoreCase(content, query);
    if (index < 0) {
      return Optional.empty();
    }
    return Optional.of(
        new SessionSearchHit(sessionId, seq, at, role, excerpt(content, index, query.length())));
  }

  private static int indexOfIgnoreCase(String text, String needle) {
    var limit = text.length() - needle.length();
    for (var i = 0; i <= limit; i++) {
      if (text.regionMatches(true, i, needle, 0, needle.length())) {
        return i;
      }
    }
    return -1;
  }

  private static String excerpt(String text, int matchStart, int matchLength) {
    var start = Math.max(0, matchStart - SNIPPET_RADIUS);
    if (start > 0
        && start < matchStart
        && Character.isSurrogatePair(text.charAt(start - 1), text.charAt(start))) {
      start++;
    }
    var end = Math.min(text.length(), matchStart + matchLength + SNIPPET_RADIUS);
    if (end < text.length()
        && end > matchStart + matchLength
        && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) {
      end--;
    }
    var raw = text.substring(start, end).replace('\r', ' ').replace('\n', ' ');
    var prefix = start > 0 ? "..." : "";
    var suffix = end < text.length() ? "..." : "";
    return prefix + raw + suffix;
  }
}
