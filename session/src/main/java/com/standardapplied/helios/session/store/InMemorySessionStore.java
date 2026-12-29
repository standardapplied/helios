/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A {@link SessionStore} and {@link SessionLogQuery} that holds every session's log in this
 * process's memory, keyed by {@code (owner, sessionId)}, for tests and for sessions that need to
 * outlive a handle but not the process. {@link #append} checks and writes under one lock per store.
 */
public final class InMemorySessionStore implements SessionStore, SessionLogQuery {

  private record Key(Principal owner, String sessionId) {}

  private final Map<Key, List<SessionEntry>> logs = new HashMap<>();

  /**
   * Creates an empty store, holding no session. It is safe to share between threads and between the
   * sessions of one process; what it holds is lost when the process ends.
   */
  public InMemorySessionStore() {}

  @Override
  public StoredSession load(Principal owner, String sessionId) {
    var log = entries(owner, sessionId);
    return StoredSession.fold(sessionId, log.size(), log);
  }

  @Override
  public void append(
      Principal owner, String sessionId, long expectedLastSeq, List<SessionEntry> entries) {
    var batch = AppendArguments.batch(owner, sessionId, entries);
    var key = new Key(owner, sessionId);
    synchronized (logs) {
      var lastSeq = logs.getOrDefault(key, List.of()).size();
      if (lastSeq != expectedLastSeq) {
        throw new SessionConflictException(sessionId, expectedLastSeq, lastSeq);
      }
      logs.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(batch);
    }
  }

  /**
   * The session's whole log, in order.
   *
   * @param owner the verified principal owning the session; non-null
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @return a copy of the log; empty for a session never written under {@code owner}
   */
  public List<SessionEntry> entries(Principal owner, String sessionId) {
    var key = key(owner, sessionId);
    synchronized (logs) {
      return List.copyOf(logs.getOrDefault(key, List.of()));
    }
  }

  /**
   * Remove a session belonging to {@code owner}.
   *
   * @param owner the verified principal owning the session; non-null
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @return whether the store held it
   */
  public boolean delete(Principal owner, String sessionId) {
    var key = key(owner, sessionId);
    synchronized (logs) {
      return logs.remove(key) != null;
    }
  }

  @Override
  public List<SessionSummary> listSessions(Principal owner, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    SessionLogQuery.requireValidLimit(limit);
    var summaries = new ArrayList<SessionSummary>();
    synchronized (logs) {
      for (var entry : logs.entrySet()) {
        if (entry.getKey().owner().equals(owner)) {
          SessionLogScanner.summarize(entry.getKey().sessionId(), entry.getValue())
              .ifPresent(summaries::add);
        }
      }
    }
    return summaries.stream().sorted(SessionSummary.RECENT_FIRST).limit(limit).toList();
  }

  @Override
  public List<SequencedEntry> readSlice(
      Principal owner, String sessionId, long fromSeq, int limit) {
    var key = key(owner, sessionId);
    SessionLogQuery.requireValidFromSeq(fromSeq);
    SessionLogQuery.requireValidLimit(limit);
    synchronized (logs) {
      var log = logs.get(key);
      if (log == null || log.isEmpty()) {
        return List.of();
      }
      return SessionLogScanner.slice(log, fromSeq, limit);
    }
  }

  @Override
  public List<SessionSearchHit> search(
      Principal owner, Optional<String> sessionId, String query, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    Objects.requireNonNull(sessionId, "sessionId must not be null");
    sessionId.ifPresent(SessionStore::requireValidId);
    SessionLogQuery.requireValidQuery(query);
    SessionLogQuery.requireValidLimit(limit);
    var snapshot = snapshotOwnerLogs(owner, sessionId);
    var hits = new ArrayList<SessionSearchHit>();
    for (var session : snapshot.entrySet()) {
      SessionLogScanner.collectHits(session.getKey(), session.getValue(), query, hits);
    }
    return hits.stream().sorted(SessionSearchHit.RECENT_FIRST).limit(limit).toList();
  }

  private Map<String, List<SessionEntry>> snapshotOwnerLogs(
      Principal owner, Optional<String> sessionId) {
    var snapshot = new HashMap<String, List<SessionEntry>>();
    synchronized (logs) {
      if (sessionId.isPresent()) {
        var sid = sessionId.orElseThrow();
        var list = logs.get(new Key(owner, sid));
        if (list != null && !list.isEmpty()) {
          snapshot.put(sid, List.copyOf(list));
        }
        return snapshot;
      }
      for (var entry : logs.entrySet()) {
        if (entry.getKey().owner().equals(owner) && !entry.getValue().isEmpty()) {
          snapshot.put(entry.getKey().sessionId(), List.copyOf(entry.getValue()));
        }
      }
    }
    return snapshot;
  }

  private static Key key(Principal owner, String sessionId) {
    Objects.requireNonNull(owner, "owner must not be null");
    return new Key(owner, SessionStore.requireValidId(sessionId));
  }
}
