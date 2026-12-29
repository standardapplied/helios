/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.common.SecretRegistry;
import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.tool.ToolContext;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.tools.ToolArgs;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Executes {@link SessionHistoryTools} calls: validates arguments, enforces {@link
 * SessionHistoryTools.Scope}, redacts stored message text before matching/excerpting when secrets
 * are registered, and shields internal store errors from model-visible output.
 */
final class SessionHistoryExecutor {

  private static final Logger LOGGER = Logger.getLogger(SessionHistoryTools.class.getName());
  private static final int MAX_SECRET_VERIFY_FETCH = 1_000;

  private SessionHistoryExecutor() {}

  static ToolResult executeList(SessionLogQuery query, Map<String, Object> args, ToolContext ctx) {
    ctx.cancellation().throwIfCancelled();
    var limit = parseLimit(SessionHistoryTools.LIST_NAME, args);
    if (limit.error != null) {
      return limit.error;
    }
    var secrets = ctx.sessionContext().secrets();
    try {
      var summaries = query.listSessions(ctx.sessionContext().principal(), limit.value);
      return ToolResult.success(SessionHistoryFormat.formatSummaries(summaries));
    } catch (SessionStoreException e) {
      return storeFailure(SessionHistoryTools.LIST_NAME, secrets, e);
    }
  }

  static ToolResult executeSearch(
      SessionLogQuery query,
      SessionHistoryTools.Scope scope,
      Map<String, Object> args,
      ToolContext ctx) {
    ctx.cancellation().throwIfCancelled();
    var needle = ToolArgs.stringArg(args, "query");
    if (Strings.isBlank(needle)) {
      return ToolResult.failure(
          SessionHistoryTools.SEARCH_NAME + ": 'query' is required and must not be blank");
    }
    var limit = parseLimit(SessionHistoryTools.SEARCH_NAME, args);
    if (limit.error != null) {
      return limit.error;
    }
    var target = resolveSessionId(SessionHistoryTools.SEARCH_NAME, scope, false, args, ctx);
    if (target.error != null) {
      return target.error;
    }
    var secrets = ctx.sessionContext().secrets();
    try {
      var hits =
          searchHits(
              query,
              ctx.sessionContext().principal(),
              target.sessionId,
              needle,
              limit.value,
              secrets);
      return ToolResult.success(SessionHistoryFormat.formatHits(hits, secrets));
    } catch (SessionStoreException e) {
      return storeFailure(SessionHistoryTools.SEARCH_NAME, secrets, e);
    }
  }

  static ToolResult executeRead(
      SessionLogQuery query,
      SessionHistoryTools.Scope scope,
      Map<String, Object> args,
      ToolContext ctx) {
    ctx.cancellation().throwIfCancelled();
    var fromSeq = parseLongParam(SessionHistoryTools.READ_NAME, args, "fromSeq", 1L);
    if (fromSeq.error != null) {
      return fromSeq.error;
    }
    if (fromSeq.value < 1) {
      return ToolResult.failure(
          SessionHistoryTools.READ_NAME + ": 'fromSeq' must be at least 1, got " + fromSeq.value);
    }
    var limit = parseLimit(SessionHistoryTools.READ_NAME, args);
    if (limit.error != null) {
      return limit.error;
    }
    var target = resolveSessionId(SessionHistoryTools.READ_NAME, scope, true, args, ctx);
    if (target.error != null) {
      return target.error;
    }
    var sid = target.sessionId.orElseThrow();
    var secrets = ctx.sessionContext().secrets();
    try {
      var fetched =
          query.readSlice(ctx.sessionContext().principal(), sid, fromSeq.value, limit.value + 1);
      var hasMore = fetched.size() > limit.value;
      var page = hasMore ? fetched.subList(0, limit.value) : fetched;
      return ToolResult.success(
          SessionHistoryFormat.formatSlice(sid, page, fromSeq.value, hasMore, secrets));
    } catch (SessionStoreException e) {
      return storeFailure(SessionHistoryTools.READ_NAME, secrets, e);
    }
  }

  private static List<SessionSearchHit> searchHits(
      SessionLogQuery query,
      Principal owner,
      Optional<String> sessionId,
      String needle,
      int limit,
      SecretRegistry secrets) {
    if (secrets.size() == 0) {
      return query.search(owner, sessionId, needle, limit);
    }
    var redactor = secrets.redactor();
    var fetchLimit = Math.min(Math.max(limit * 4, 64), MAX_SECRET_VERIFY_FETCH);
    var candidates = query.search(owner, sessionId, needle, fetchLimit);
    var verified = new ArrayList<SessionSearchHit>(Math.min(limit, candidates.size()));
    for (var hit : candidates) {
      var slice = query.readSlice(owner, hit.sessionId(), hit.seq(), 1);
      if (slice.isEmpty() || slice.getFirst().seq() != hit.seq()) {
        continue;
      }
      if (!(slice.getFirst().entry() instanceof SessionEntry.MessageAdded added)) {
        continue;
      }
      var content = added.message().content();
      if (content == null || content.isEmpty()) {
        continue;
      }
      var redacted = redactor.redact(content).text();
      SessionSearchHit.matchText(
              hit.sessionId(),
              hit.seq(),
              added.at(),
              added.message().role().name(),
              redacted,
              needle)
          .ifPresent(verified::add);
      if (verified.size() == limit) {
        break;
      }
    }
    return List.copyOf(verified);
  }

  private static ToolResult storeFailure(
      String toolName, SecretRegistry secrets, SessionStoreException e) {
    var detail = e.getMessage() == null ? "" : secrets.redactor().redact(e.getMessage()).text();
    LOGGER.log(
        Level.WARNING, "{0} failed to query session store: {1}", new Object[] {toolName, detail});
    return ToolResult.failure(toolName + ": unable to read session history");
  }

  private static ParsedInt parseLimit(String toolName, Map<String, Object> args) {
    var parsed = parseLongParam(toolName, args, "limit", SessionHistoryTools.DEFAULT_LIMIT);
    if (parsed.error != null) {
      return new ParsedInt(0, parsed.error);
    }
    if (parsed.value <= 0) {
      return new ParsedInt(
          0, ToolResult.failure(toolName + ": 'limit' must be positive, got " + parsed.value));
    }
    return new ParsedInt((int) Math.min(parsed.value, SessionHistoryTools.MAX_LIMIT), null);
  }

  private static ParsedLong parseLongParam(
      String toolName, Map<String, Object> args, String name, long defaultValue) {
    var raw = args.get(name);
    if (raw == null) {
      return new ParsedLong(defaultValue, null);
    }
    if (!(raw instanceof Number)) {
      return new ParsedLong(
          0, ToolResult.failure(toolName + ": '" + name + "' must be an integer"));
    }
    try {
      return new ParsedLong(ToolArgs.longArg(args, name, defaultValue), null);
    } catch (ArithmeticException e) {
      return new ParsedLong(0, ToolResult.failure(toolName + ": '" + name + "' is out of range"));
    }
  }

  private static ResolvedSession resolveSessionId(
      String toolName,
      SessionHistoryTools.Scope scope,
      boolean defaultToCurrent,
      Map<String, Object> args,
      ToolContext ctx) {
    var rawSessionId = args.get("sessionId");
    if (rawSessionId != null && !(rawSessionId instanceof String)) {
      return new ResolvedSession(
          Optional.empty(), ToolResult.failure(toolName + ": 'sessionId' must be a string"));
    }
    var current = ctx.sessionContext().sessionId();
    var requested = rawSessionId instanceof String s ? s : "";
    if (scope == SessionHistoryTools.Scope.CURRENT_SESSION) {
      if (!Strings.isBlank(requested) && !requested.equals(current)) {
        return new ResolvedSession(
            Optional.empty(),
            ToolResult.failure(toolName + ": access is limited to the current session"));
      }
      return validateSessionId(toolName, current);
    }
    if (Strings.isBlank(requested)) {
      return defaultToCurrent
          ? validateSessionId(toolName, current)
          : new ResolvedSession(Optional.empty(), null);
    }
    return validateSessionId(toolName, requested);
  }

  private static ResolvedSession validateSessionId(String toolName, String candidate) {
    try {
      return new ResolvedSession(Optional.of(SessionStore.requireValidId(candidate)), null);
    } catch (IllegalArgumentException e) {
      return new ResolvedSession(
          Optional.empty(),
          ToolResult.failure(toolName + ": invalid sessionId: " + e.getMessage()));
    }
  }

  private record ParsedInt(int value, ToolResult error) {}

  private record ParsedLong(long value, ToolResult error) {}

  private record ResolvedSession(Optional<String> sessionId, ToolResult error) {}
}
