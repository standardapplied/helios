/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Shared in-memory log scanning operations used by {@link InMemorySessionStore} and {@link
 * FileSessionLogQueries}.
 */
final class SessionLogScanner {

  private SessionLogScanner() {}

  static Optional<SessionSummary> summarize(String sessionId, List<SessionEntry> entries) {
    if (entries.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new SessionSummary(
            sessionId, entries.size(), entries.getFirst().at(), entries.getLast().at()));
  }

  static List<SequencedEntry> slice(List<SessionEntry> entries, long fromSeq, int limit) {
    if (fromSeq > entries.size()) {
      return List.of();
    }
    var start = Math.toIntExact(fromSeq - 1);
    var end = (int) Math.min(entries.size(), (long) start + limit);
    var out = new ArrayList<SequencedEntry>(end - start);
    for (var i = start; i < end; i++) {
      out.add(new SequencedEntry(i + 1L, entries.get(i)));
    }
    return List.copyOf(out);
  }

  static void collectHits(
      String sessionId, List<SessionEntry> entries, String query, List<SessionSearchHit> out) {
    for (var i = 0; i < entries.size(); i++) {
      SessionSearchHit.match(sessionId, i + 1L, entries.get(i), query).ifPresent(out::add);
    }
  }
}
