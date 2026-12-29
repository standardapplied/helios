/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.tool.ParameterType;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolParameter;
import com.standardapplied.helios.session.tools.ToolArgs;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.session.tools.ToolPermissionKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Opt-in read-only retrieval tools ({@code SessionList}, {@code SessionSearch}, {@code
 * SessionRead}) over a {@link SessionLogQuery}. They bridge the durable append-only session log
 * back into the active context window on demand — recovering detail lost to compaction or recalling
 * earlier conversations of the same {@link com.standardapplied.helios.core.common.Principal}.
 *
 * <p>Every call is strictly scoped by {@link
 * com.standardapplied.helios.core.tool.SessionContext#principal()} — never by any model-supplied
 * tenant or user argument — and marked {@link ToolCategory#READ} and {@linkplain
 * ToolBinding#concurrencySafe() concurrency-safe} so the model can search and read multiple slices
 * in parallel within a turn.
 *
 * <p>Choose {@link Scope#CURRENT_SESSION} (the default) for post-compaction recall within the
 * active conversation only, or {@link Scope#PRINCIPAL_SESSIONS} to also allow searching and reading
 * past sessions owned by the same principal.
 */
public final class SessionHistoryTools {

  /** Tool name that lists stored sessions of the owning principal. */
  public static final String LIST_NAME = "SessionList";

  /** Tool name that searches stored conversation logs by case-insensitive substring. */
  public static final String SEARCH_NAME = "SessionSearch";

  /** Tool name that reads a bounded sequence-number slice of a stored session log. */
  public static final String READ_NAME = "SessionRead";

  /** Default page size when {@code limit} is omitted. */
  public static final int DEFAULT_LIMIT = 20;

  /** Upper bound clamped on any {@code limit} argument. */
  public static final int MAX_LIMIT = 100;

  /** Which sessions the retrieval tools may inspect. */
  public enum Scope {
    /** Only the active session ({@code ctx.sessionContext().sessionId()}). */
    CURRENT_SESSION,
    /** Any session stored under {@code ctx.sessionContext().principal()}. */
    PRINCIPAL_SESSIONS
  }

  private SessionHistoryTools() {}

  /**
   * Build the retrieval tool bindings scoped to {@link Scope#CURRENT_SESSION} ({@code
   * SessionSearch} and {@code SessionRead}).
   *
   * @param query the backing log query store; non-null
   * @return immutable list of bindings
   * @throws NullPointerException if {@code query} is null
   */
  public static List<ToolBinding> bindings(SessionLogQuery query) {
    return bindings(query, Scope.CURRENT_SESSION);
  }

  /**
   * Build the retrieval tool bindings for {@code scope}: {@code SessionSearch} and {@code
   * SessionRead} for {@link Scope#CURRENT_SESSION}, plus {@code SessionList} for {@link
   * Scope#PRINCIPAL_SESSIONS}.
   *
   * @param query the backing log query store; non-null
   * @param scope session visibility scope; non-null
   * @return immutable list of bindings
   * @throws NullPointerException if {@code query} or {@code scope} is null
   */
  public static List<ToolBinding> bindings(SessionLogQuery query, Scope scope) {
    Objects.requireNonNull(query, "query must not be null");
    Objects.requireNonNull(scope, "scope must not be null");
    return scope == Scope.PRINCIPAL_SESSIONS
        ? List.of(listBinding(query), searchBinding(query, scope), readBinding(query, scope))
        : List.of(searchBinding(query, scope), readBinding(query, scope));
  }

  /**
   * Build the {@code SessionList} binding listing sessions owned by the current principal.
   *
   * @param query the backing log query store; non-null
   * @return the tool binding
   * @throws NullPointerException if {@code query} is null
   */
  public static ToolBinding listBinding(SessionLogQuery query) {
    Objects.requireNonNull(query, "query must not be null");
    var tool =
        Tool.newBuilder()
            .withName(LIST_NAME)
            .withDescription(
                "Lists stored sessions belonging to the current user, most recently updated first,"
                    + " returning each session id, entry count and timestamps.")
            .withParameters(
                List.of(
                    ToolParameter.newBuilder()
                        .withName("limit")
                        .withType(ParameterType.INTEGER)
                        .withDescription(
                            "Maximum sessions to return (default "
                                + DEFAULT_LIMIT
                                + ", max "
                                + MAX_LIMIT
                                + ").")
                        .withRequired(false)
                        .build()))
            .withExecutor((args, ctx) -> SessionHistoryExecutor.executeList(query, args, ctx))
            .build();
    return ToolBinding.newBuilder(tool)
        .withCategory(ToolCategory.READ)
        .withConcurrencySafe(true)
        .build();
  }

  /**
   * Build the {@code SessionSearch} binding searching stored message text under {@code scope}.
   *
   * @param query the backing log query store; non-null
   * @param scope session visibility scope; non-null
   * @return the tool binding
   * @throws NullPointerException if {@code query} or {@code scope} is null
   */
  public static ToolBinding searchBinding(SessionLogQuery query, Scope scope) {
    Objects.requireNonNull(query, "query must not be null");
    Objects.requireNonNull(scope, "scope must not be null");
    var params = new ArrayList<ToolParameter>();
    params.add(
        ToolParameter.newBuilder()
            .withName("query")
            .withType(ParameterType.STRING)
            .withDescription("Case-insensitive substring to search for in stored messages.")
            .withRequired(true)
            .build());
    if (scope == Scope.PRINCIPAL_SESSIONS) {
      params.add(
          ToolParameter.newBuilder()
              .withName("sessionId")
              .withType(ParameterType.STRING)
              .withDescription(
                  "Optional session id to narrow the search; omit to search all of the current"
                      + " user's sessions.")
              .withRequired(false)
              .build());
    }
    params.add(
        ToolParameter.newBuilder()
            .withName("limit")
            .withType(ParameterType.INTEGER)
            .withDescription(
                "Maximum matches to return (default " + DEFAULT_LIMIT + ", max " + MAX_LIMIT + ").")
            .withRequired(false)
            .build());
    var description =
        scope == Scope.PRINCIPAL_SESSIONS
            ? "Searches stored messages across the current user's sessions (including pre-compaction"
                + " turns) for a case-insensitive substring and returns matching session ids,"
                + " sequence numbers and snippets."
            : "Searches the current session's full stored log (including pre-compaction turns) for"
                + " a case-insensitive substring and returns matching sequence numbers and"
                + " snippets.";
    var tool =
        Tool.newBuilder()
            .withName(SEARCH_NAME)
            .withDescription(description)
            .withParameters(params)
            .withExecutor(
                (args, ctx) -> SessionHistoryExecutor.executeSearch(query, scope, args, ctx))
            .build();
    return ToolBinding.newBuilder(tool)
        .withCategory(ToolCategory.READ)
        .withPermissionKeyExtractor(args -> permissionKey(SEARCH_NAME, scope, args))
        .withConcurrencySafe(true)
        .build();
  }

  /**
   * Build the {@code SessionRead} binding reading a sequence-number slice under {@code scope}.
   *
   * <p>Under {@link Scope#PRINCIPAL_SESSIONS}, the permission key carries the requested {@code
   * sessionId} (or an empty argument when {@code sessionId} is omitted to read the active session).
   *
   * @param query the backing log query store; non-null
   * @param scope session visibility scope; non-null
   * @return the tool binding
   * @throws NullPointerException if {@code query} or {@code scope} is null
   */
  public static ToolBinding readBinding(SessionLogQuery query, Scope scope) {
    Objects.requireNonNull(query, "query must not be null");
    Objects.requireNonNull(scope, "scope must not be null");
    var params = new ArrayList<ToolParameter>();
    if (scope == Scope.PRINCIPAL_SESSIONS) {
      params.add(
          ToolParameter.newBuilder()
              .withName("sessionId")
              .withType(ParameterType.STRING)
              .withDescription("Session id to read; defaults to the current session if omitted.")
              .withRequired(false)
              .build());
    }
    params.add(
        ToolParameter.newBuilder()
            .withName("fromSeq")
            .withType(ParameterType.INTEGER)
            .withDescription("1-based starting sequence number (default 1).")
            .withRequired(false)
            .build());
    params.add(
        ToolParameter.newBuilder()
            .withName("limit")
            .withType(ParameterType.INTEGER)
            .withDescription(
                "Maximum entries to read (default " + DEFAULT_LIMIT + ", max " + MAX_LIMIT + ").")
            .withRequired(false)
            .build());
    var description =
        scope == Scope.PRINCIPAL_SESSIONS
            ? "Reads a bounded slice of stored entries (roles, timestamps, message text, tool-call"
                + " names and attachment counts) from a session belonging to the current user"
                + " starting at fromSeq (including pre-compaction turns)."
            : "Reads a bounded slice of stored entries (roles, timestamps, message text, tool-call"
                + " names and attachment counts) from the current session starting at fromSeq"
                + " (including pre-compaction turns).";
    var tool =
        Tool.newBuilder()
            .withName(READ_NAME)
            .withDescription(description)
            .withParameters(params)
            .withExecutor(
                (args, ctx) -> SessionHistoryExecutor.executeRead(query, scope, args, ctx))
            .build();
    return ToolBinding.newBuilder(tool)
        .withCategory(ToolCategory.READ)
        .withPermissionKeyExtractor(args -> permissionKey(READ_NAME, scope, args))
        .withConcurrencySafe(true)
        .build();
  }

  private static ToolPermissionKey permissionKey(
      String toolName, Scope scope, Map<String, Object> args) {
    if (scope == Scope.CURRENT_SESSION) {
      return ToolPermissionKey.of(toolName);
    }
    var id = ToolArgs.stringArg(args, "sessionId");
    return new ToolPermissionKey(toolName, Strings.isBlank(id) ? "" : id);
  }
}
