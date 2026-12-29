/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * Summary metadata for one stored session belonging to a {@link
 * com.standardapplied.helios.core.common.Principal}.
 *
 * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
 * @param lastSeq highest sequence number stored for the session; strictly positive
 * @param createdAt timestamp of the session's first entry; non-null
 * @param updatedAt timestamp of the session's last entry; non-null
 */
public record SessionSummary(String sessionId, long lastSeq, Instant createdAt, Instant updatedAt) {

  /** Canonical ordering: most recently updated first, tie-broken by {@code sessionId} ascending. */
  public static final Comparator<SessionSummary> RECENT_FIRST =
      Comparator.comparing(SessionSummary::updatedAt)
          .reversed()
          .thenComparing(SessionSummary::sessionId);

  /**
   * Validates the summary components.
   *
   * @throws NullPointerException if a reference component is null
   * @throws IllegalArgumentException if {@code sessionId} is invalid or {@code lastSeq} is not
   *     positive
   */
  public SessionSummary {
    SessionStore.requireValidId(sessionId);
    if (lastSeq < 1) {
      throw new IllegalArgumentException("lastSeq must be at least 1, got " + lastSeq);
    }
    Objects.requireNonNull(createdAt, "createdAt must not be null");
    Objects.requireNonNull(updatedAt, "updatedAt must not be null");
  }
}
