/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */

package com.standardapplied.helios.persistence.sql;

import java.util.Optional;

/**
 * SQL constants for {@code helios_session_entries} operations, scoped by {@code (tenant, subject,
 * session_id)}.
 */
public final class SessionEntrySql {

  private SessionEntrySql() {}

  /**
   * Insert a batch's first entry only when the session's last sequence number under {@code (tenant,
   * subject, session_id)} is the one the writer expects; parameters are the row's eight columns,
   * then {@code tenant}, {@code subject}, {@code session_id} and that number.
   */
  public static final String INSERT_FIRST =
      """
      INSERT INTO %s.helios_session_entries
          (tenant, subject, session_id, seq, type, run_id, entry, created_at)
      SELECT ?, ?, ?, ?, ?, ?, ?, ?
      WHERE (SELECT COALESCE(MAX(seq), 0) FROM %s.helios_session_entries
             WHERE tenant = ? AND subject = ? AND session_id = ?) = ?
      """;

  public static final String INSERT =
      """
      INSERT INTO %s.helios_session_entries
          (tenant, subject, session_id, seq, type, run_id, entry, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?)
      """;

  /** The rows from the session's last {@code replaced} row, or its first row, to its last. */
  public static final String LOAD =
      """
      SELECT seq, entry
      FROM %s.helios_session_entries
      WHERE tenant = ? AND subject = ? AND session_id = ?
        AND seq >= COALESCE(
            (SELECT MAX(seq) FROM %s.helios_session_entries
             WHERE tenant = ? AND subject = ? AND session_id = ? AND type = 'replaced'),
            0)
      ORDER BY seq
      """;

  public static final String ENTRIES =
      """
      SELECT seq, entry
      FROM %s.helios_session_entries
      WHERE tenant = ? AND subject = ? AND session_id = ?
      ORDER BY seq
      """;

  public static final String LAST_SEQ =
      """
      SELECT COALESCE(MAX(seq), 0) AS last_seq
      FROM %s.helios_session_entries
      WHERE tenant = ? AND subject = ? AND session_id = ?
      """;

  /**
   * Conflicts with every insert and delete, so a deletion neither interleaves with an append nor
   * with another deletion.
   */
  public static final String LOCK_WRITERS =
      "LOCK TABLE %s.helios_session_entries IN SHARE ROW EXCLUSIVE MODE";

  public static final String DELETE =
      """
      DELETE FROM %s.helios_session_entries
      WHERE tenant = ? AND subject = ? AND session_id = ?
      """;

  public static final String READ_SLICE =
      """
      SELECT seq, entry
      FROM %s.helios_session_entries
      WHERE tenant = ? AND subject = ? AND session_id = ? AND seq >= ?
      ORDER BY seq ASC
      LIMIT ?
      """;

  private static final String LIST_SESSIONS_PREFIX =
      """
      WITH bounds AS (
          SELECT session_id,
                 MIN(seq) AS first_seq,
                 MAX(seq) AS last_seq
          FROM %s.helios_session_entries
          WHERE tenant = ? AND subject = ?
          GROUP BY session_id
      )
      SELECT b.session_id,
             b.last_seq,
             f.entry AS first_entry,
             l.entry AS last_entry,
             l.created_at AS updated_at
      FROM bounds b
      JOIN %s.helios_session_entries f
        ON f.tenant = ? AND f.subject = ? AND f.session_id = b.session_id AND f.seq = b.first_seq
      JOIN %s.helios_session_entries l
        ON l.tenant = ? AND l.subject = ? AND l.session_id = b.session_id AND l.seq = b.last_seq
      """;

  /**
   * Builds the paginated session-listing query returning each session's first and last entry JSON
   * and last {@code created_at} timestamp, ordered by {@code updated_at DESC, session_id ASC}.
   *
   * @param withCursor whether to apply a keyset cursor {@code (updated_at, session_id)}
   * @return parameterized SQL template with {@code %s} schema placeholders
   */
  public static String listSessionsQuery(boolean withCursor) {
    var cursor =
        withCursor ? "WHERE l.created_at < ? OR (l.created_at = ? AND b.session_id > ?)\n" : "";
    return LIST_SESSIONS_PREFIX + cursor + "ORDER BY l.created_at DESC, b.session_id ASC\nLIMIT ?";
  }

  /**
   * Builds a keyset-paginated message-search query ordered by {@code created_at DESC, session_id
   * ASC, seq DESC}.
   *
   * @param scopedToSession whether to restrict to one {@code session_id}
   * @param likePreFilter whether to apply a locale-independent {@code LOWER(entry COLLATE "C") LIKE
   *     ? ESCAPE '!'} superset pre-filter
   * @param withCursor whether to apply a keyset cursor
   * @return parameterized SQL template with {@code %s} schema placeholder
   */
  public static String searchQuery(
      boolean scopedToSession, boolean likePreFilter, boolean withCursor) {
    var sql =
        new StringBuilder(
            """
            SELECT session_id, seq, entry, created_at
            FROM %s.helios_session_entries
            WHERE tenant = ? AND subject = ? AND type = 'message'
            """);
    if (scopedToSession) {
      sql.append("  AND session_id = ?\n");
    }
    if (likePreFilter) {
      sql.append("  AND LOWER(entry COLLATE \"C\") LIKE ? ESCAPE '!'\n");
    }
    if (withCursor) {
      if (scopedToSession) {
        sql.append("  AND (created_at < ? OR (created_at = ? AND seq < ?))\n");
      } else {
        sql.append(
            "  AND (created_at < ? OR (created_at = ? AND session_id > ?)"
                + " OR (created_at = ? AND session_id = ? AND seq < ?))\n");
      }
    }
    return sql.append("ORDER BY created_at DESC, session_id ASC, seq DESC\nLIMIT ?").toString();
  }

  /**
   * Builds a locale-independent {@code LOWER(entry COLLATE "C") LIKE ? ESCAPE '!'} superset pattern
   * when {@code query} contains only JSON-verbatim printable ASCII characters (excluding {@code "}
   * and {@code \}) and at least one literal character unaffected by non-ASCII Unicode case folding.
   * Letters {@code i}, {@code k}, and {@code s} (which Java {@link String#regionMatches} folds with
   * {@code İ}, {@code ı}, {@code K}, and {@code ſ}) become {@code %} wildcards so non-ASCII rows
   * that match in Java are never dropped by SQL.
   *
   * @param query non-blank search substring
   * @return the escaped {@code LIKE} pattern, or empty when SQL pre-filtering must be skipped
   */
  public static Optional<String> likePattern(String query) {
    var out = new StringBuilder(query.length() + 4);
    out.append('%');
    var hasLiteral = false;
    for (var i = 0; i < query.length(); i++) {
      var c = query.charAt(i);
      if (!isJsonVerbatimAscii(c)) {
        return Optional.empty();
      }
      var lower = toAsciiLower(c);
      if (isCrossScriptAsciiFold(lower)) {
        appendWildcard(out);
      } else {
        hasLiteral = true;
        appendLikeLiteral(out, lower);
      }
    }
    if (!hasLiteral) {
      return Optional.empty();
    }
    appendWildcard(out);
    return Optional.of(out.toString());
  }

  private static boolean isJsonVerbatimAscii(char c) {
    return c >= 0x20 && c <= 0x7E && c != '"' && c != '\\';
  }

  private static char toAsciiLower(char c) {
    return c >= 'A' && c <= 'Z' ? (char) (c + 32) : c;
  }

  private static boolean isCrossScriptAsciiFold(char lower) {
    return lower == 'i' || lower == 'k' || lower == 's';
  }

  private static void appendWildcard(StringBuilder out) {
    if (out.charAt(out.length() - 1) != '%') {
      out.append('%');
    }
  }

  private static void appendLikeLiteral(StringBuilder out, char lower) {
    if (lower == '!' || lower == '%' || lower == '_') {
      out.append('!');
    }
    out.append(lower);
  }
}
