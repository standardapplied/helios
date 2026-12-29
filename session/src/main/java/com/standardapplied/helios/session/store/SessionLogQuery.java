/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.common.Validate;
import java.util.List;
import java.util.Optional;

/**
 * Segregated read-only query surface over durable session logs stored in a {@link SessionStore}.
 * Every operation is strictly scoped by the verified owning {@link Principal} ({@code tenant} and
 * {@code subject}) and reads the full append-only log — including messages written prior to context
 * compaction ({@link SessionEntry.HistoryReplaced}).
 *
 * <p>Kept separate from {@link SessionStore} (Interface Segregation) so minimal stores need only
 * implement {@code load} and {@code append}, while {@link InMemorySessionStore}, {@link
 * FileSessionStore} and {@code PgSessionStore} implement both.
 *
 * <p>Implementations are thread-safe.
 */
public interface SessionLogQuery {

  /**
   * List stored sessions belonging to {@code owner}, ordered most recently updated first (per
   * {@link SessionSummary#RECENT_FIRST}), up to {@code limit} sessions.
   *
   * @param owner the verified principal owning the sessions; non-null
   * @param limit maximum number of sessions to return; strictly positive
   * @return immutable list of session summaries; empty when {@code owner} has no stored sessions
   * @throws NullPointerException if {@code owner} is null
   * @throws IllegalArgumentException if {@code limit} is not positive
   * @throws SessionStoreException if the store cannot be read
   */
  List<SessionSummary> listSessions(Principal owner, int limit);

  /**
   * Read a contiguous slice of raw log entries belonging to {@code (owner, sessionId)} starting at
   * 1-based sequence number {@code fromSeq}, ordered by {@code seq} ascending, up to {@code limit}
   * entries. Unlike {@link SessionStore#load}, this returns verbatim pre-compaction entries as well
   * as {@link SessionEntry.HistoryReplaced} and {@link SessionEntry.RunEnded} markers.
   *
   * @param owner the verified principal owning the session; non-null
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @param fromSeq 1-based inclusive starting sequence number; at least {@code 1}
   * @param limit maximum number of entries to return; strictly positive
   * @return immutable list of sequenced entries; empty if the session does not exist under {@code
   *     owner} or {@code fromSeq} is past the session's last sequence number
   * @throws NullPointerException if {@code owner} or {@code sessionId} is null
   * @throws IllegalArgumentException if {@code sessionId} is invalid, {@code fromSeq < 1}, or
   *     {@code limit <= 0}
   * @throws SessionStoreException if the store cannot be read
   */
  List<SequencedEntry> readSlice(Principal owner, String sessionId, long fromSeq, int limit);

  /**
   * Search {@link SessionEntry.MessageAdded} entries belonging to {@code owner} (optionally
   * narrowed to a single {@code sessionId}) for case-insensitive substring matches of {@code
   * query}, ordered most recent first (per {@link SessionSearchHit#RECENT_FIRST}), up to {@code
   * limit} hits.
   *
   * @param owner the verified principal owning the sessions; non-null
   * @param sessionId optional session id to narrow the search; non-null, and when present valid per
   *     {@link SessionStore#requireValidId}
   * @param query non-blank case-insensitive substring to match against message text
   * @param limit maximum number of hits to return; strictly positive
   * @return immutable list of matching hits
   * @throws NullPointerException if {@code owner}, {@code sessionId} or {@code query} is null
   * @throws IllegalArgumentException if a present {@code sessionId} is invalid, {@code query} is
   *     blank, or {@code limit <= 0}
   * @throws SessionStoreException if the store cannot be read
   */
  List<SessionSearchHit> search(
      Principal owner, Optional<String> sessionId, String query, int limit);

  /**
   * Validate a query {@code limit}.
   *
   * @param limit maximum items to return
   * @return {@code limit}
   * @throws IllegalArgumentException if {@code limit <= 0}
   */
  static int requireValidLimit(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive, got " + limit);
    }
    return limit;
  }

  /**
   * Validate a 1-based starting sequence number.
   *
   * @param fromSeq 1-based sequence number
   * @return {@code fromSeq}
   * @throws IllegalArgumentException if {@code fromSeq < 1}
   */
  static long requireValidFromSeq(long fromSeq) {
    if (fromSeq < 1) {
      throw new IllegalArgumentException("fromSeq must be at least 1, got " + fromSeq);
    }
    return fromSeq;
  }

  /**
   * Validate a search query string.
   *
   * @param query search substring
   * @return {@code query}
   * @throws NullPointerException if {@code query} is null
   * @throws IllegalArgumentException if {@code query} is blank
   */
  static String requireValidQuery(String query) {
    return Validate.notBlank("query", query);
  }
}
