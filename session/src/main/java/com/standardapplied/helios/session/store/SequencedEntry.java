/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import java.util.Objects;

/**
 * One stored {@link SessionEntry} paired with its 1-based sequence number in the session log.
 *
 * @param seq 1-based sequence number; at least {@code 1}
 * @param entry the stored entry; non-null
 */
public record SequencedEntry(long seq, SessionEntry entry) {

  /**
   * Validates the entry pair.
   *
   * @throws NullPointerException if {@code entry} is null
   * @throws IllegalArgumentException if {@code seq} is less than {@code 1}
   */
  public SequencedEntry {
    if (seq < 1) {
      throw new IllegalArgumentException("seq must be at least 1, got " + seq);
    }
    Objects.requireNonNull(entry, "entry must not be null");
  }
}
