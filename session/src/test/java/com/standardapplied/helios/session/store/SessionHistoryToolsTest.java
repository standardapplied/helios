/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.InlineFile;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Role;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.core.tool.ToolContext;
import com.standardapplied.helios.core.tool.ToolOutcome;
import com.standardapplied.helios.session.AgentSession;
import com.standardapplied.helios.session.CompactionResult;
import com.standardapplied.helios.session.ResultMessage;
import com.standardapplied.helios.session.SessionLimits;
import com.standardapplied.helios.session.SessionOptions;
import com.standardapplied.helios.session.store.SessionHistoryTools.Scope;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.session.tools.ToolPermissionKey;
import com.standardapplied.helios.testing.ScriptedModel;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

final class SessionHistoryToolsTest {

  private static final Principal ALICE = new Principal("acme", "alice");
  private static final Principal BOB = new Principal("acme", "bob");
  private static final Instant T1 = Instant.parse("2026-10-27T10:00:00Z");
  private static final Instant T2 = Instant.parse("2026-10-27T10:05:00Z");

  private static ToolContext ctx(Principal owner, String sessionId, SecretRegistry secrets) {
    var sessionCtx =
        new SessionContext(sessionId, owner, new CancellationToken(), Clock.systemUTC(), secrets);
    return new ToolContext(sessionCtx, new CancellationToken(), Duration.ofSeconds(30), k -> false);
  }

  private static ToolContext ctx(Principal owner, String sessionId) {
    return ctx(owner, sessionId, new SecretRegistry());
  }

  @Test
  void bindingsExposeExpectedToolsCategoriesPermissionsAndConcurrencySafety() {
    var store = new InMemorySessionStore();
    var current = SessionHistoryTools.bindings(store);
    assertEquals(
        List.of(SessionHistoryTools.SEARCH_NAME, SessionHistoryTools.READ_NAME),
        current.stream().map(ToolBinding::name).toList());
    var principal = SessionHistoryTools.bindings(store, Scope.PRINCIPAL_SESSIONS);
    assertEquals(
        List.of(
            SessionHistoryTools.LIST_NAME,
            SessionHistoryTools.SEARCH_NAME,
            SessionHistoryTools.READ_NAME),
        principal.stream().map(ToolBinding::name).toList());

    for (var binding : principal) {
      assertEquals(ToolCategory.READ, binding.category());
      assertTrue(binding.concurrencySafe());
    }
    assertEquals(
        new ToolPermissionKey(SessionHistoryTools.SEARCH_NAME, "chat-1"),
        principal
            .get(1)
            .canonicalize(
                new ToolCall("c1", SessionHistoryTools.SEARCH_NAME, Map.of("sessionId", "chat-1")))
            .key());
    assertEquals(
        new ToolPermissionKey(SessionHistoryTools.READ_NAME, "chat-2"),
        principal
            .get(2)
            .canonicalize(
                new ToolCall("c2", SessionHistoryTools.READ_NAME, Map.of("sessionId", "chat-2")))
            .key());
    assertEquals(
        ToolPermissionKey.of(SessionHistoryTools.SEARCH_NAME),
        principal
            .get(1)
            .canonicalize(
                new ToolCall("c3", SessionHistoryTools.SEARCH_NAME, Map.of("sessionId", "   ")))
            .key());
    assertEquals(
        ToolPermissionKey.of(SessionHistoryTools.READ_NAME),
        current
            .get(1)
            .canonicalize(
                new ToolCall("c4", SessionHistoryTools.READ_NAME, Map.of("sessionId", "other")))
            .key());

    assertThrows(NullPointerException.class, () -> SessionHistoryTools.bindings(null));
    assertThrows(NullPointerException.class, () -> SessionHistoryTools.bindings(store, null));
  }

  @Test
  void currentSessionScopeRecallsPreCompactionHistoryAndBlocksOtherSessions() {
    var store = new InMemorySessionStore();
    store.append(
        ALICE,
        "sess-1",
        0,
        List.of(
            new SessionEntry.MessageAdded(
                "run-1", T1, Message.user("OAuth callback failed with E_REDIRECT_402")),
            new SessionEntry.MessageAdded(
                "run-1",
                T1.plusSeconds(1),
                Message.assistant(
                    "Checking logs",
                    List.of(new ToolCall("t1", "Read", Map.of("path", "auth.log"))),
                    Map.of())),
            new SessionEntry.MessageAdded(
                "run-1", T1.plusSeconds(2), Message.tool("t1", "Read", "callback=https://a.test")),
            new SessionEntry.HistoryReplaced("run-1", T2, List.of(Message.user("short summary"))),
            new SessionEntry.RunEnded("run-1", T2, "Success", Optional.of("all fixed"))));
    store.append(
        ALICE,
        "sess-other",
        0,
        List.of(new SessionEntry.MessageAdded("run-1", T1, Message.user("E_REDIRECT_402 other"))));

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                new ToolCall("c1", SessionHistoryTools.SEARCH_NAME, Map.of("query", "E_REDIRECT")),
                new ToolCall(
                    "c2", SessionHistoryTools.READ_NAME, Map.of("fromSeq", 1, "limit", 10)),
                new ToolCall(
                    "c3",
                    SessionHistoryTools.READ_NAME,
                    Map.of("sessionId", "sess-other", "fromSeq", 1)))
            .withTextTurn("Found E_REDIRECT_402 and https://a.test")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withPrincipal(ALICE)
            .withSessionId("sess-1")
            .withStore(store)
            .withTools(SessionHistoryTools.bindings(store))
            .build();

    try (var session = AgentSession.open(options)) {
      var terminal = Await.value("run", session.send("What was the OAuth error?"));
      assertInstanceOf(ResultMessage.Success.class, terminal);
    }

    var toolMessages = model.calls().get(1).stream().filter(m -> m.role() == Role.TOOL).toList();
    assertEquals(3, toolMessages.size());
    assertTrue(toolMessages.get(0).content().contains("sess-1#1"));
    assertFalse(toolMessages.get(0).content().contains("sess-other"));
    assertTrue(toolMessages.get(1).content().contains("E_REDIRECT_402"));
    assertTrue(toolMessages.get(1).content().contains("tool=Read"));
    assertTrue(toolMessages.get(1).content().contains("calls=[Read]"));
    assertTrue(toolMessages.get(1).content().contains("HISTORY_REPLACED (1 messages)"));
    assertTrue(toolMessages.get(1).content().contains("RUN_ENDED run=run-1 terminal=Success"));
    assertTrue(toolMessages.get(2).content().contains("access is limited to the current session"));
  }

  @Test
  void principalScopeRecallsPastSessionsAcrossRunsWhileIsolatingOtherPrincipals() {
    var store = new InMemorySessionStore();
    store.append(
        ALICE,
        "sess-mon",
        0,
        List.of(
            new SessionEntry.MessageAdded(
                "run-1", T1, Message.user("Set Postgres pool timeout to 45s"))));
    store.append(
        BOB,
        "sess-mon",
        0,
        List.of(
            new SessionEntry.MessageAdded(
                "run-1", T2, Message.user("Bob's secret Postgres pool timeout is 999s"))));
    store.append(
        BOB,
        "sess-bob",
        0,
        List.of(new SessionEntry.MessageAdded("run-1", T2, Message.user("Bob private notes"))));

    var model =
        ScriptedModel.newBuilder()
            .withToolCallsTurn(
                new ToolCall("c1", SessionHistoryTools.LIST_NAME, Map.of()),
                new ToolCall(
                    "c2", SessionHistoryTools.SEARCH_NAME, Map.of("query", "postgres pool")),
                new ToolCall(
                    "c3",
                    SessionHistoryTools.READ_NAME,
                    Map.of("sessionId", "sess-mon", "fromSeq", 1)),
                new ToolCall(
                    "c4",
                    SessionHistoryTools.READ_NAME,
                    Map.of("sessionId", "sess-bob", "fromSeq", 1)))
            .withTextTurn("45s")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withPrincipal(ALICE)
            .withSessionId("sess-fri")
            .withStore(store)
            .withTools(SessionHistoryTools.bindings(store, Scope.PRINCIPAL_SESSIONS))
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(ResultMessage.Success.class, Await.value("run", session.send("recall")));
    }

    var toolMessages = model.calls().get(1).stream().filter(m -> m.role() == Role.TOOL).toList();
    assertTrue(toolMessages.get(0).content().contains("sess-mon"));
    assertFalse(toolMessages.get(0).content().contains("sess-bob"));
    assertTrue(toolMessages.get(1).content().contains("45s"));
    assertFalse(toolMessages.get(1).content().contains("999s"));
    assertTrue(toolMessages.get(2).content().contains("45s"));
    assertFalse(toolMessages.get(2).content().contains("999s"));
    assertTrue(toolMessages.get(3).content().contains("No entries found for session sess-bob"));
  }

  @Test
  void postCompactionRecallWorksWithinASingleMultiTurnSession() {
    var store = new InMemorySessionStore();
    var compactedOnce = new java.util.concurrent.atomic.AtomicBoolean();
    var model =
        ScriptedModel.newBuilder()
            .withTextTurn("Noted")
            .withToolCallsTurn(
                new ToolCall("c1", SessionHistoryTools.SEARCH_NAME, Map.of("query", "CODE_9876")))
            .withTextTurn("remembered")
            .build();
    var options =
        SessionOptions.newBuilder()
            .withModel(model)
            .withPrincipal(ALICE)
            .withSessionId("sess-live")
            .withStore(store)
            .withTools(SessionHistoryTools.bindings(store))
            .withLimits(SessionLimits.newBuilder().withMaxContextTokens(1_000).build())
            .withTokenCounter(
                messages ->
                    !compactedOnce.get() && messages.size() >= 3 ? 10_000L : 10L * messages.size())
            .withContextCompactor(
                (history, ctx) -> {
                  compactedOnce.set(true);
                  return new CompactionResult(
                      List.of(Message.user("summary without code")),
                      com.standardapplied.helios.core.model.Response.Usage.of(1, 1),
                      "stub");
                })
            .build();

    try (var session = AgentSession.open(options)) {
      assertInstanceOf(
          ResultMessage.Success.class,
          Await.value("run 1", session.send("Verification CODE_9876")));
      assertInstanceOf(
          ResultMessage.Success.class,
          Await.value("run 2", session.send("What was the verification code?")));
    }

    assertTrue(compactedOnce.get());
    assertFalse(model.calls().get(1).toString().contains("CODE_9876"));
    var searchOut =
        model.calls().get(2).stream()
            .filter(m -> m.role() == Role.TOOL)
            .findFirst()
            .orElseThrow()
            .content();
    assertTrue(searchOut.contains("CODE_9876"));
  }

  @Test
  void truncationTrimsPartialSecretsAndEmitsContinuationMarkers() {
    var secrets = new SecretRegistry();
    var secret = "sk-secret-value-999999";
    secrets.register("API_KEY", secret);
    var store = new InMemorySessionStore();
    var bigEntries = new ArrayList<SessionEntry>();
    for (var i = 0; i < 12; i++) {
      var text = "x".repeat(SessionHistoryFormat.MAX_ENTRY_CHARS - 6) + secret + "tail";
      bigEntries.add(new SessionEntry.MessageAdded("run-1", T1.plusSeconds(i), Message.user(text)));
    }
    store.append(ALICE, "big", 0, bigEntries);

    var readTool = SessionHistoryTools.readBinding(store, Scope.CURRENT_SESSION).tool();
    var result =
        readTool.executor().execute(Map.of("fromSeq", 1, "limit", 50), ctx(ALICE, "big", secrets));
    assertInstanceOf(ToolOutcome.Succeeded.class, result.outcome());
    assertFalse(result.output().contains("sk-sec"), "partial secret must not survive cut");
    assertFalse(result.output().contains("999999"), "secret tail must not survive cut");
    assertTrue(result.output().contains("[truncated "));
    assertTrue(result.output().contains("[truncated: call SessionRead with fromSeq="));

    var pageResult =
        readTool.executor().execute(Map.of("fromSeq", 1, "limit", 2), ctx(ALICE, "big", secrets));
    assertTrue(
        pageResult.output().contains("[page limit reached: call SessionRead with fromSeq=3"));

    var exactEnd =
        readTool.executor().execute(Map.of("fromSeq", 11, "limit", 2), ctx(ALICE, "big", secrets));
    assertFalse(
        exactEnd.output().contains("[page limit reached"),
        "exact end-of-log page must not emit a false continuation hint");
  }

  @Test
  void searchRedactsBeforeMatchingToBlockLeadingPartialSecretLeakAndExfiltrationOracle() {
    var secrets = new SecretRegistry();
    var secret = "sk-prod-1234567890";
    secrets.register("API_KEY", secret);
    var store = new InMemorySessionStore();
    var leadingSecretMsg = "a".repeat(20) + secret + " " + "b".repeat(85) + "needle";
    store.append(
        ALICE,
        "s1",
        0,
        List.of(
            new SessionEntry.MessageAdded("run-1", T1, Message.user(leadingSecretMsg)),
            new SessionEntry.MessageAdded(
                "run-1", T1.plusSeconds(1), Message.user("token=" + secret + " only")),
            new SessionEntry.MessageAdded(
                "run-1", T1.plusSeconds(2), Message.user("prod deployment succeeded"))));

    var searchTool = SessionHistoryTools.searchBinding(store, Scope.CURRENT_SESSION).tool();
    var context = ctx(ALICE, "s1", secrets);

    var leading = searchTool.executor().execute(Map.of("query", "needle"), context);
    assertInstanceOf(ToolOutcome.Succeeded.class, leading.outcome());
    assertTrue(leading.output().contains("needle"));
    assertFalse(leading.output().contains("1234567890"));
    assertFalse(leading.output().contains("sk-prod"));

    var oracleProbe = searchTool.executor().execute(Map.of("query", "sk-prod-1"), context);
    assertEquals("No matches found.", oracleProbe.output());

    var realHits = searchTool.executor().execute(Map.of("query", "prod", "limit", 1), context);
    assertTrue(realHits.output().contains("prod deployment succeeded"));
    assertFalse(realHits.output().contains("1234567890"));
  }

  @Test
  void toolsValidateArgumentsHandleStoreErrorsAndRespectCancellation() {
    SessionLogQuery failing =
        new SessionLogQuery() {
          @Override
          public List<SessionSummary> listSessions(Principal owner, int limit) {
            throw new SessionStoreException("/var/secret/path/tenant-hash/db down", null);
          }

          @Override
          public List<SequencedEntry> readSlice(
              Principal owner, String sessionId, long fromSeq, int limit) {
            throw new SessionStoreException("/var/secret/path/tenant-hash/db down", null);
          }

          @Override
          public List<SessionSearchHit> search(
              Principal owner, Optional<String> sessionId, String query, int limit) {
            throw new SessionStoreException("/var/secret/path/tenant-hash/db down", null);
          }
        };

    var listTool = SessionHistoryTools.listBinding(failing).tool();
    var searchTool = SessionHistoryTools.searchBinding(failing, Scope.PRINCIPAL_SESSIONS).tool();
    var readTool = SessionHistoryTools.readBinding(failing, Scope.PRINCIPAL_SESSIONS).tool();
    var context = ctx(ALICE, "s1");

    assertTrue(listTool.executor().execute(Map.of("limit", 0), context).output().contains("limit"));
    assertTrue(
        listTool.executor().execute(Map.of("limit", "5"), context).output().contains("integer"));
    var listErr = listTool.executor().execute(Map.of(), context).output();
    assertTrue(listErr.contains("unable to read session history"));
    assertFalse(listErr.contains("/var/secret"));

    assertTrue(
        searchTool.executor().execute(Map.of("query", "  "), context).output().contains("query"));
    assertTrue(
        searchTool
            .executor()
            .execute(Map.of("query", "hi", "limit", -1), context)
            .output()
            .contains("limit"));
    assertTrue(
        searchTool
            .executor()
            .execute(Map.of("query", "hi", "sessionId", 123), context)
            .output()
            .contains("string"));
    assertTrue(
        searchTool
            .executor()
            .execute(Map.of("query", "hi", "sessionId", "../bad"), context)
            .output()
            .contains("invalid sessionId"));
    var searchErr =
        searchTool.executor().execute(Map.of("query", "hi", "limit", 500), context).output();
    assertTrue(searchErr.contains("unable to read session history"));
    assertFalse(searchErr.contains("/var/secret"));

    assertTrue(
        readTool.executor().execute(Map.of("fromSeq", 0), context).output().contains("fromSeq"));
    assertTrue(
        readTool.executor().execute(Map.of("fromSeq", "21"), context).output().contains("integer"));
    assertTrue(
        readTool
            .executor()
            .execute(
                Map.of("fromSeq", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)), context)
            .output()
            .contains("out of range"));
    assertTrue(readTool.executor().execute(Map.of("limit", 0), context).output().contains("limit"));
    assertTrue(
        readTool
            .executor()
            .execute(Map.of("sessionId", "../bad"), context)
            .output()
            .contains("invalid sessionId"));
    assertTrue(
        readTool
            .executor()
            .execute(Map.of(), ctx(ALICE, "invalid session id"))
            .output()
            .contains("invalid sessionId"));
    var readErr = readTool.executor().execute(Map.of(), context).output();
    assertTrue(readErr.contains("unable to read session history"));
    assertFalse(readErr.contains("/var/secret"));

    var cancelledToken = new CancellationToken();
    cancelledToken.cancel("stopped");
    var cancelledCtx =
        new ToolContext(
            SessionContext.forTesting("s1", ALICE),
            cancelledToken,
            Duration.ofSeconds(10),
            k -> false);
    assertThrows(
        CancellationException.class, () -> listTool.executor().execute(Map.of(), cancelledCtx));
    assertThrows(
        CancellationException.class,
        () -> searchTool.executor().execute(Map.of("query", "x"), cancelledCtx));
    assertThrows(
        CancellationException.class, () -> readTool.executor().execute(Map.of(), cancelledCtx));
  }

  @Test
  void emptyResultsAndSearchTruncationAreFormattedCleanly() {
    var store = new InMemorySessionStore();
    var listTool = SessionHistoryTools.listBinding(store).tool();
    var searchTool = SessionHistoryTools.searchBinding(store, Scope.CURRENT_SESSION).tool();
    var context = ctx(ALICE, "empty");

    assertEquals(
        "No stored sessions found.", listTool.executor().execute(Map.of(), context).output());
    assertEquals(
        "No matches found.",
        searchTool.executor().execute(Map.of("query", "anything"), context).output());

    var manyEntries = new ArrayList<SessionEntry>();
    for (var i = 0; i < 200; i++) {
      manyEntries.add(
          new SessionEntry.MessageAdded(
              "run-1", T1.plusSeconds(i), Message.user("needle " + "y".repeat(250))));
    }
    store.append(ALICE, "many", 0, manyEntries);
    var bigSearch =
        SessionHistoryTools.searchBinding(store, Scope.CURRENT_SESSION)
            .tool()
            .executor()
            .execute(Map.of("query", "needle", "limit", 100), ctx(ALICE, "many"));
    assertTrue(bigSearch.output().contains("many#"));
    assertTrue(
        SessionHistoryTools.searchBinding(store, Scope.CURRENT_SESSION)
            .tool()
            .executor()
            .execute(Map.of("query", "needle", "sessionId", "other"), ctx(ALICE, "many"))
            .output()
            .contains("access is limited to the current session"));

    store.append(
        ALICE,
        "with-att",
        0,
        List.of(
            new SessionEntry.MessageAdded(
                "run-1",
                T1,
                Message.user("see image", List.of(InlineFile.of(new byte[] {1}, "image/png"))))));
    var attOut =
        SessionHistoryTools.readBinding(store, Scope.CURRENT_SESSION)
            .tool()
            .executor()
            .execute(Map.of(), ctx(ALICE, "with-att"))
            .output();
    assertTrue(attOut.contains("attachments=1"));
  }
}
