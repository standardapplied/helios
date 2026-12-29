/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Principal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only {@link SessionLogQuery} execution over a {@link FileSessionStore}'s partitioned
 * directory tree.
 */
final class FileSessionLogQueries {

  private final FileSessionStore store;

  FileSessionLogQueries(FileSessionStore store) {
    this.store = store;
  }

  List<SessionSummary> listSessions(Principal owner, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    SessionLogQuery.requireValidLimit(limit);
    var summaries = new ArrayList<SessionSummary>();
    for (var sid : listSessionIds(owner)) {
      SessionLogScanner.summarize(sid, store.entries(owner, sid)).ifPresent(summaries::add);
    }
    return summaries.stream().sorted(SessionSummary.RECENT_FIRST).limit(limit).toList();
  }

  List<SequencedEntry> readSlice(Principal owner, String sessionId, long fromSeq, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    SessionStore.requireValidId(sessionId);
    SessionLogQuery.requireValidFromSeq(fromSeq);
    SessionLogQuery.requireValidLimit(limit);
    return SessionLogScanner.slice(store.entries(owner, sessionId), fromSeq, limit);
  }

  List<SessionSearchHit> search(
      Principal owner, Optional<String> sessionId, String query, int limit) {
    Objects.requireNonNull(owner, "owner must not be null");
    Objects.requireNonNull(sessionId, "sessionId must not be null");
    sessionId.ifPresent(SessionStore::requireValidId);
    SessionLogQuery.requireValidQuery(query);
    SessionLogQuery.requireValidLimit(limit);
    var sessionIds = sessionId.map(List::of).orElseGet(() -> listSessionIds(owner));
    var hits = new ArrayList<SessionSearchHit>();
    for (var sid : sessionIds) {
      SessionLogScanner.collectHits(sid, store.entries(owner, sid), query, hits);
    }
    return hits.stream().sorted(SessionSearchHit.RECENT_FIRST).limit(limit).toList();
  }

  private List<String> listSessionIds(Principal owner) {
    var ownerDir = store.ownerDirectory(owner);
    var tenantDir = ownerDir.getParent();
    if (Files.isSymbolicLink(tenantDir) || Files.isSymbolicLink(ownerDir)) {
      throw new SessionStoreException("cannot list sessions under " + ownerDir, null);
    }
    if (!Files.exists(ownerDir, LinkOption.NOFOLLOW_LINKS)) {
      return List.of();
    }
    try (var listing = Files.list(ownerDir)) {
      var ids = new ArrayList<String>();
      for (var child : listing.toList()) {
        var name = child.getFileName().toString();
        if (!name.endsWith(FileSessionStore.SUFFIX)) {
          continue;
        }
        if (Files.isSymbolicLink(child)) {
          throw new SessionStoreException("cannot list sessions under " + ownerDir, null);
        }
        if (!Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        var stem = name.substring(0, name.length() - FileSessionStore.SUFFIX.length());
        if (isValidId(stem)) {
          ids.add(stem);
        }
      }
      return ids;
    } catch (NoSuchFileException e) {
      return List.of();
    } catch (IOException e) {
      throw new SessionStoreException("cannot list sessions under " + ownerDir, e);
    }
  }

  private static boolean isValidId(String candidate) {
    try {
      SessionStore.requireValidId(candidate);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }
}
