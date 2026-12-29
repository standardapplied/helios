/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A {@link SessionStore} that holds every session's log in this process's memory, keyed by {@code
 * (owner, sessionId)}, for tests and for sessions that need to outlive a handle but not the
 * process. {@link #append} checks and writes under one lock per store.
 */
public final class InMemorySessionStore implements SessionStore {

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

  private static Key key(Principal owner, String sessionId) {
    Objects.requireNonNull(owner, "owner must not be null");
    return new Key(owner, SessionStore.requireValidId(sessionId));
  }
}
