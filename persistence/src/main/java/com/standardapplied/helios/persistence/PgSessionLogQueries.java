/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */

package com.standardapplied.helios.persistence;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.persistence.sql.SessionEntrySql;
import com.standardapplied.helios.session.store.SequencedEntry;
import com.standardapplied.helios.session.store.SessionEntry;
import com.standardapplied.helios.session.store.SessionEntryJson;
import com.standardapplied.helios.session.store.SessionLogQuery;
import com.standardapplied.helios.session.store.SessionSearchHit;
import com.standardapplied.helios.session.store.SessionStore;
import com.standardapplied.helios.session.store.SessionStoreException;
import com.standardapplied.helios.session.store.SessionSummary;
import io.helidon.dbclient.DbRow;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Executes {@link SessionLogQuery} reads for {@link PgSessionStore} over {@code
 * helios_session_entries}, strictly scoped by {@code (tenant, subject)}.
 *
 * <p>Both {@link #listSessions} and {@link #search} use bounded keyset pagination so pgJDBC never
 * buffers an unbounded result set in memory, and drain any rows sharing the boundary microsecond so
 * nanosecond {@link java.time.Instant} ordering from the stored JSON matches {@code
 * InMemorySessionStore} and {@code FileSessionStore} exactly.
 */
final class PgSessionLogQueries {

  static final int DEFAULT_PAGE_SIZE = 256;

  private final PgConfig config;
  private final int pageSize;

  PgSessionLogQueries(PgConfig config) {
    this(config, DEFAULT_PAGE_SIZE);
  }

  PgSessionLogQueries(PgConfig config, int pageSize) {
    this.config = config;
    this.pageSize = pageSize;
  }

  List<SessionSummary> listSessions(Principal owner, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    SessionLogQuery.requireValidLimit(limit);
    var batchSize = Math.min(Math.max(limit + 16, 32), pageSize);
    try {
      return PgSessionLogQueries.<SummaryRow, SessionSummary>collectPages(
          batchSize,
          limit,
          SessionSummary.RECENT_FIRST,
          SummaryRow::updatedAt,
          cursor ->
              fetchSummaryRows(
                  config.qualify(SessionEntrySql.listSessionsQuery(cursor != null)),
                  listParams(owner, cursor, batchSize)),
          row -> Optional.of(row.summary()));
    } catch (RuntimeException e) {
      throw new SessionStoreException("cannot list sessions", e);
    }
  }

  List<SequencedEntry> readSlice(Principal owner, String sessionId, long fromSeq, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    SessionStore.requireValidId(sessionId);
    SessionLogQuery.requireValidFromSeq(fromSeq);
    SessionLogQuery.requireValidLimit(limit);
    try (var rows =
        config
            .dbClient()
            .execute()
            .query(
                config.qualify(SessionEntrySql.READ_SLICE),
                owner.tenant(),
                owner.subject(),
                sessionId,
                fromSeq,
                limit)) {
      return rows.map(PgSessionLogQueries::readEntry).toList();
    } catch (RuntimeException e) {
      throw new SessionStoreException("cannot read session " + sessionId, e);
    }
  }

  List<SessionSearchHit> search(
      Principal owner, Optional<String> sessionId, String query, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    Objects.requireNonNull(sessionId, "sessionId must not be null");
    sessionId.ifPresent(SessionStore::requireValidId);
    SessionLogQuery.requireValidQuery(query);
    SessionLogQuery.requireValidLimit(limit);
    var likePattern = SessionEntrySql.likePattern(query);
    var batchSize = Math.min(Math.max(limit * 4, 32), pageSize);
    try {
      return PgSessionLogQueries.<SearchRow, SessionSearchHit>collectPages(
          batchSize,
          limit,
          SessionSearchHit.RECENT_FIRST,
          SearchRow::createdAt,
          cursor ->
              fetchSearchRows(
                  config.qualify(
                      SessionEntrySql.searchQuery(
                          sessionId.isPresent(), likePattern.isPresent(), cursor != null)),
                  searchParams(owner, sessionId, likePattern, cursor, batchSize)),
          row -> SessionSearchHit.match(row.sessionId(), row.seq(), row.entry(), query));
    } catch (RuntimeException e) {
      throw new SessionStoreException("cannot search sessions", e);
    }
  }

  private static <R, T> List<T> collectPages(
      int batchSize,
      int limit,
      Comparator<T> order,
      Function<R, OffsetDateTime> rowTime,
      Function<R, List<R>> pageFetcher,
      Function<R, Optional<T>> mapper) {
    var collected = new ArrayList<T>();
    OffsetDateTime cutoff = null;
    R cursor = null;
    while (true) {
      var page = pageFetcher.apply(cursor);
      var reachedCutoff = false;
      for (var row : page) {
        var at = rowTime.apply(row);
        if (cutoff != null && at.isBefore(cutoff)) {
          reachedCutoff = true;
          break;
        }
        mapper.apply(row).ifPresent(collected::add);
        if (cutoff == null && collected.size() >= limit) {
          cutoff = at;
        }
        cursor = row;
      }
      if (reachedCutoff || page.size() < batchSize) {
        break;
      }
    }
    return collected.stream().sorted(order).limit(limit).toList();
  }

  private List<SummaryRow> fetchSummaryRows(String sql, Object[] params) {
    try (var rows = config.dbClient().execute().query(sql, params)) {
      return rows.map(PgSessionLogQueries::readSummaryRow).toList();
    }
  }

  private List<SearchRow> fetchSearchRows(String sql, Object[] params) {
    try (var rows = config.dbClient().execute().query(sql, params)) {
      return rows.map(PgSessionLogQueries::readSearchRow).toList();
    }
  }

  private static Object[] listParams(Principal owner, SummaryRow cursor, int batchSize) {
    var tenant = owner.tenant();
    var subject = owner.subject();
    if (cursor == null) {
      return new Object[] {tenant, subject, tenant, subject, tenant, subject, batchSize};
    }
    return new Object[] {
      tenant,
      subject,
      tenant,
      subject,
      tenant,
      subject,
      cursor.updatedAt(),
      cursor.updatedAt(),
      cursor.summary().sessionId(),
      batchSize
    };
  }

  private static Object[] searchParams(
      Principal owner,
      Optional<String> sessionId,
      Optional<String> likePattern,
      SearchRow cursor,
      int batchSize) {
    var params = new ArrayList<Object>(10);
    params.add(owner.tenant());
    params.add(owner.subject());
    sessionId.ifPresent(params::add);
    likePattern.ifPresent(params::add);
    if (cursor != null) {
      appendSearchCursor(params, sessionId.isPresent(), cursor);
    }
    params.add(batchSize);
    return params.toArray();
  }

  private static void appendSearchCursor(
      List<Object> params, boolean scopedToSession, SearchRow cursor) {
    params.add(cursor.createdAt());
    params.add(cursor.createdAt());
    if (scopedToSession) {
      params.add(cursor.seq());
      return;
    }
    params.add(cursor.sessionId());
    params.add(cursor.createdAt());
    params.add(cursor.sessionId());
    params.add(cursor.seq());
  }

  private static SummaryRow readSummaryRow(DbRow row) {
    var first = SessionEntryJson.read(row.column("first_entry").getString());
    var last = SessionEntryJson.read(row.column("last_entry").getString());
    var summary =
        new SessionSummary(
            row.column("session_id").getString(),
            row.column("last_seq").getLong(),
            first.at(),
            last.at());
    return new SummaryRow(summary, row.column("updated_at").get(OffsetDateTime.class));
  }

  private static SequencedEntry readEntry(DbRow row) {
    return new SequencedEntry(
        row.column("seq").getLong(), SessionEntryJson.read(row.column("entry").getString()));
  }

  private static SearchRow readSearchRow(DbRow row) {
    return new SearchRow(
        row.column("session_id").getString(),
        row.column("seq").getLong(),
        SessionEntryJson.read(row.column("entry").getString()),
        row.column("created_at").get(OffsetDateTime.class));
  }

  private record SummaryRow(SessionSummary summary, OffsetDateTime updatedAt) {}

  private record SearchRow(
      String sessionId, long seq, SessionEntry entry, OffsetDateTime createdAt) {}
}
