/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.session.store.SequencedEntry;
import com.standardapplied.helios.session.store.SessionEntry;
import com.standardapplied.helios.session.store.SessionLogQuery;
import com.standardapplied.helios.session.store.SessionSearchHit;
import com.standardapplied.helios.session.store.SessionStore;
import com.standardapplied.helios.session.store.SessionSummary;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Shared contract tests for every {@link SessionLogQuery} implementation ({@code
 * InMemorySessionStore}, {@code FileSessionStore}, {@code PgSessionStore}).
 */
public interface SessionLogQueryContract {

  /** The primary test principal. */
  Principal QUERY_OWNER = new Principal("acme", "alice");

  /** Another user in the same tenant. */
  Principal OTHER_SUBJECT = new Principal("acme", "bob");

  /** Same subject name in another tenant. */
  Principal OTHER_TENANT = new Principal("globex", "alice");

  /**
   * A fresh store implementing both {@link SessionStore} and {@link SessionLogQuery}.
   *
   * @return the store under test
   */
  SessionStore queryableStore();

  private SessionLogQuery queryOf(SessionStore store) {
    return (SessionLogQuery) store;
  }

  private static SessionEntry messageAt(String text, Instant at) {
    return new SessionEntry.MessageAdded("run-1", at, Message.user(text));
  }

  private static SessionEntry assistantAt(String text, Instant at) {
    return new SessionEntry.MessageAdded("run-1", at, Message.assistant(text));
  }

  @Test
  default void listSessionsOrdersMostRecentFirstAndEnforcesPrincipalIsolation() {
    var store = queryableStore();
    var query = queryOf(store);
    var t1 = Instant.parse("2026-10-27T10:00:00Z");
    var t2 = Instant.parse("2026-10-27T10:05:00Z");
    var t3 = Instant.parse("2026-10-27T10:10:00Z");

    store.append(QUERY_OWNER, "sess-old", 0, List.of(messageAt("old", t1)));
    store.append(QUERY_OWNER, "sess-b", 0, List.of(messageAt("b1", t1), assistantAt("b2", t3)));
    store.append(QUERY_OWNER, "sess-a", 0, List.of(messageAt("a1", t2), assistantAt("a2", t3)));
    store.append(OTHER_SUBJECT, "sess-bob", 0, List.of(messageAt("bob", t3)));
    store.append(OTHER_TENANT, "sess-globex", 0, List.of(messageAt("globex", t3)));

    assertEquals(
        List.of(
            new SessionSummary("sess-a", 2, t2, t3),
            new SessionSummary("sess-b", 2, t1, t3),
            new SessionSummary("sess-old", 1, t1, t1)),
        query.listSessions(QUERY_OWNER, 10));
    assertEquals(
        List.of(new SessionSummary("sess-a", 2, t2, t3), new SessionSummary("sess-b", 2, t1, t3)),
        query.listSessions(QUERY_OWNER, 2));
    assertEquals(List.of(), query.listSessions(new Principal("initech", "carol"), 10));
  }

  @Test
  default void readSliceReturnsPreCompactionEntriesPaginatedAndIsolated() {
    var store = queryableStore();
    var query = queryOf(store);
    var t1 = Instant.parse("2026-10-27T10:00:00Z");
    var t2 = Instant.parse("2026-10-27T10:01:00Z");
    var t3 = Instant.parse("2026-10-27T10:02:00Z");
    var t4 = Instant.parse("2026-10-27T10:03:00Z");

    var e1 = messageAt("oauth error E_REDIRECT_402", t1);
    var e2 = assistantAt("fixed callback url", t2);
    var e3 =
        new SessionEntry.HistoryReplaced("run-1", t3, List.of(Message.user("compact summary")));
    var e4 = new SessionEntry.RunEnded("run-1", t4, "Success", Optional.of("done"));

    store.append(QUERY_OWNER, "chat-1", 0, List.of(e1, e2, e3, e4));
    store.append(OTHER_SUBJECT, "chat-1", 0, List.of(messageAt("bob secret", t1)));

    assertEquals(
        List.of(new SequencedEntry(1, e1), new SequencedEntry(2, e2)),
        query.readSlice(QUERY_OWNER, "chat-1", 1, 2));
    assertEquals(
        List.of(new SequencedEntry(3, e3), new SequencedEntry(4, e4)),
        query.readSlice(QUERY_OWNER, "chat-1", 3, 5));
    assertEquals(List.of(), query.readSlice(QUERY_OWNER, "chat-1", 5, 10));
    assertEquals(List.of(), query.readSlice(OTHER_TENANT, "chat-1", 1, 10));
  }

  @Test
  default void
      searchFindsCaseInsensitivePreCompactionMatchesAndIgnoresJsonKeysAndCompactedCopies() {
    var store = queryableStore();
    var query = queryOf(store);
    var t1 = Instant.parse("2026-10-27T10:00:00Z");
    var t2 = Instant.parse("2026-10-27T10:01:00Z");
    var t3 = Instant.parse("2026-10-27T10:02:00Z");

    store.append(
        QUERY_OWNER,
        "s1",
        0,
        List.of(
            messageAt("Postgres Pool Timeout = 30s", t1),
            new SessionEntry.HistoryReplaced(
                "run-1", t2, List.of(Message.user("Postgres Pool Timeout summary"))),
            new SessionEntry.RunEnded("run-1", t2, "Success", Optional.of("Postgres Pool done"))));
    store.append(
        QUERY_OWNER,
        "s2",
        0,
        List.of(
            assistantAt("Adjusted postgres pool to 15s\nwith \"quoted\" \\path and 100%_ok", t3)));
    store.append(OTHER_SUBJECT, "s1", 0, List.of(messageAt("Bob's Postgres Pool secret", t3)));

    var allHits = query.search(QUERY_OWNER, Optional.empty(), "postgres pool", 10);
    assertEquals(2, allHits.size());
    assertEquals("s2", allHits.get(0).sessionId());
    assertEquals(1L, allHits.get(0).seq());
    assertEquals("ASSISTANT", allHits.get(0).role());
    assertTrue(allHits.get(0).snippet().contains("postgres pool"));
    assertEquals("s1", allHits.get(1).sessionId());
    assertEquals(1L, allHits.get(1).seq());
    assertEquals("USER", allHits.get(1).role());

    var narrowed = query.search(QUERY_OWNER, Optional.of("s1"), "POSTGRES POOL", 10);
    assertEquals(1, narrowed.size());
    assertEquals("s1", narrowed.getFirst().sessionId());

    var limited = query.search(QUERY_OWNER, Optional.empty(), "postgres pool", 1);
    assertEquals(List.of(allHits.getFirst()), limited);

    var escaped = query.search(QUERY_OWNER, Optional.empty(), "\"quoted\" \\path", 10);
    assertEquals(1, escaped.size());
    assertEquals("s2", escaped.getFirst().sessionId());

    var sqlWildcards = query.search(QUERY_OWNER, Optional.empty(), "100%_ok", 10);
    assertEquals(1, sqlWildcards.size());
    assertEquals("s2", sqlWildcards.getFirst().sessionId());

    assertEquals(List.of(), query.search(QUERY_OWNER, Optional.empty(), "runId", 10));
    assertEquals(List.of(), query.search(QUERY_OWNER, Optional.empty(), "Bob's", 10));
  }

  @Test
  default void queryMethodsValidateArguments() {
    var query = queryOf(queryableStore());

    assertThrows(NullPointerException.class, () -> query.listSessions(null, 10));
    assertThrows(IllegalArgumentException.class, () -> query.listSessions(QUERY_OWNER, 0));
    assertThrows(IllegalArgumentException.class, () -> query.listSessions(QUERY_OWNER, -1));

    assertThrows(NullPointerException.class, () -> query.readSlice(null, "s1", 1, 10));
    assertThrows(NullPointerException.class, () -> query.readSlice(null, "s1", 0, 10));
    assertThrows(NullPointerException.class, () -> query.readSlice(QUERY_OWNER, null, 1, 10));
    assertThrows(
        IllegalArgumentException.class, () -> query.readSlice(QUERY_OWNER, "../bad", 0, 10));
    assertThrows(
        IllegalArgumentException.class, () -> query.readSlice(QUERY_OWNER, "../bad", 1, 10));
    assertThrows(IllegalArgumentException.class, () -> query.readSlice(QUERY_OWNER, "s1", 0, 10));
    assertThrows(IllegalArgumentException.class, () -> query.readSlice(QUERY_OWNER, "s1", 1, 0));
    assertEquals(List.of(), query.readSlice(QUERY_OWNER, "s1", Long.MAX_VALUE, 10));

    assertThrows(
        NullPointerException.class, () -> query.search(null, Optional.empty(), "hello", 10));
    assertThrows(NullPointerException.class, () -> query.search(QUERY_OWNER, null, "hello", 10));
    assertThrows(
        NullPointerException.class, () -> query.search(QUERY_OWNER, Optional.empty(), null, 10));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.search(QUERY_OWNER, Optional.of("../bad"), "x", 10));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.search(QUERY_OWNER, Optional.empty(), "   ", 10));
    assertThrows(
        IllegalArgumentException.class, () -> query.search(QUERY_OWNER, Optional.empty(), "x", 0));
  }

  @Test
  default void searchHitSnippetHandlesLongTextWithEllipsesAndFlattensNewlines() {
    var store = queryableStore();
    var query = queryOf(store);
    var t1 = Instant.parse("2026-10-27T10:00:00Z");
    var longText = "a".repeat(150) + "\nNEEDLE\r\n" + "b".repeat(150);
    store.append(QUERY_OWNER, "long-1", 0, List.of(messageAt(longText, t1)));

    var hits = query.search(QUERY_OWNER, Optional.of("long-1"), "needle", 5);
    assertEquals(1, hits.size());
    SessionSearchHit hit = hits.getFirst();
    assertTrue(hit.snippet().startsWith("..."));
    assertTrue(hit.snippet().endsWith("..."));
    assertTrue(hit.snippet().contains("NEEDLE"));
    assertTrue(!hit.snippet().contains("\n") && !hit.snippet().contains("\r"));
  }

  @Test
  default void nanosecondOrderingTieBreakersAndNonMonotonicTimestampsMatchAcrossStores() {
    var store = queryableStore();
    var query = queryOf(store);
    var tEarlyNano = Instant.parse("2026-10-27T10:00:00.000000100Z");
    var tLateNano = Instant.parse("2026-10-27T10:00:00.000000900Z");
    var tOlder = Instant.parse("2026-10-27T09:59:59Z");
    var tTie = Instant.parse("2026-10-27T10:00:01Z");

    store.append(QUERY_OWNER, "sess-a", 0, List.of(messageAt("nano hit a", tEarlyNano)));
    store.append(QUERY_OWNER, "sess-b", 0, List.of(messageAt("nano hit b", tLateNano)));
    store.append(
        QUERY_OWNER,
        "sess-skew",
        0,
        List.of(messageAt("first skew", tTie), assistantAt("second skew", tOlder)));

    assertEquals(
        List.of(new SessionSummary("sess-b", 1, tLateNano, tLateNano)),
        query.listSessions(QUERY_OWNER, 1));
    assertEquals(
        List.of(
            new SessionSummary("sess-b", 1, tLateNano, tLateNano),
            new SessionSummary("sess-a", 1, tEarlyNano, tEarlyNano),
            new SessionSummary("sess-skew", 2, tTie, tOlder)),
        query.listSessions(QUERY_OWNER, 10));

    var topNano = query.search(QUERY_OWNER, Optional.empty(), "nano hit", 1);
    assertEquals(1, topNano.size());
    assertEquals("sess-b", topNano.getFirst().sessionId());
    assertEquals(tLateNano, topNano.getFirst().at());

    store.append(
        QUERY_OWNER,
        "tie-b",
        0,
        List.of(messageAt("tie marker 1", tTie), assistantAt("tie marker 2", tTie)));
    store.append(QUERY_OWNER, "tie-a", 0, List.of(messageAt("tie marker a", tTie)));

    var tieHits = query.search(QUERY_OWNER, Optional.empty(), "tie marker", 10);
    assertEquals(
        List.of("tie-a", "tie-b", "tie-b"),
        tieHits.stream().map(SessionSearchHit::sessionId).toList());
    assertEquals(List.of(1L, 2L, 1L), tieHits.stream().map(SessionSearchHit::seq).toList());
  }

  @Test
  default void searchMatchesUnicodeAndUnicodeToAsciiCaseFoldsConsistently() {
    var store = queryableStore();
    var query = queryOf(store);
    var t1 = Instant.parse("2026-10-27T10:00:00Z");

    store.append(
        QUERY_OWNER,
        "uni-1",
        0,
        List.of(
            messageAt("Temperature 100\u212A at caf\u00E9", t1),
            assistantAt("\u017Ftatus check in \u0130stanbul", t1.plusSeconds(1))));

    assertEquals(1, query.search(QUERY_OWNER, Optional.empty(), "100k", 10).size());
    assertEquals(1, query.search(QUERY_OWNER, Optional.empty(), "caf\u00E9", 10).size());
    assertEquals(1, query.search(QUERY_OWNER, Optional.empty(), "status", 10).size());
    assertEquals(1, query.search(QUERY_OWNER, Optional.empty(), "istanbul", 10).size());
    assertEquals(1, query.search(QUERY_OWNER, Optional.of("uni-1"), "is", 10).size());
  }
}
