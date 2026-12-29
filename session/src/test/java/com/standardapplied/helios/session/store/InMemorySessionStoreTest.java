/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.session.test.SessionLogQueryContract;
import com.standardapplied.helios.session.test.SessionStoreContract;
import java.util.List;
import org.junit.jupiter.api.Test;

final class InMemorySessionStoreTest extends SessionStoreContract
    implements SessionLogQueryContract {

  @Override
  protected SessionStore store() {
    return new InMemorySessionStore();
  }

  @Override
  public SessionStore queryableStore() {
    return store();
  }

  @Test
  void entriesAreTheWholeLogAndDeleteRemovesOnlyThatOwnersSession() {
    var store = new InMemorySessionStore();
    var other = new Principal("acme", "bob");
    var log =
        List.of(added(Message.user("a")), replaced(Message.user("s")), added(Message.user("b")));
    store.append(OWNER, SID, 0, log);
    store.append(other, SID, 0, List.of(added(Message.user("other"))));

    assertEquals(log, store.entries(OWNER, SID));
    assertTrue(store.delete(OWNER, SID));
    assertFalse(store.delete(OWNER, SID));
    assertEquals(List.of(), store.entries(OWNER, SID));
    assertEquals(0, store.load(OWNER, SID).lastSeq());
    assertEquals(1, store.load(other, SID).lastSeq());
  }

  @Test
  void aRefusedAppendLeavesNoSessionToDelete() {
    var store = new InMemorySessionStore();

    assertThrows(
        SessionConflictException.class,
        () -> store.append(OWNER, SID, 3, List.of(added(Message.user("a")))));

    assertFalse(store.delete(OWNER, SID));
  }

  @Test
  void entriesAndDeleteRejectNullOwnerAndInvalidSessionId() {
    var store = new InMemorySessionStore();

    assertThrows(NullPointerException.class, () -> store.entries(null, SID));
    assertThrows(NullPointerException.class, () -> store.delete(null, SID));
    assertThrows(IllegalArgumentException.class, () -> store.entries(OWNER, "../escape"));
    assertThrows(IllegalArgumentException.class, () -> store.delete(OWNER, "../escape"));
  }
}
