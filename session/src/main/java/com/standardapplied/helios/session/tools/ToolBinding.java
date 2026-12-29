/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.tools;

import com.standardapplied.helios.core.common.Validate;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.Tool;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Pairs a core {@link Tool} record with the v2 metadata the spec calls for — category, permission
 * key extractor, and visibility predicate.
 *
 * <p>The spec sketches Tool as a generic interface {@code Tool<I, O>} carrying these methods
 * directly. The current core {@link Tool} is a record without type parameters, so the v2 metadata
 * lives in this wrapper. When core Tool gets migrated to an interface in a future cleanup, this
 * binding collapses into the interface itself.
 *
 * <p>A path tool declares its {@link PathArgument}: {@link #canonicalize} replaces the argument's
 * value with its {@link PathSpace#canonical canonical} spelling ({@code .} or {@code ./a/b} in a
 * workspace, {@code /memories/} or {@code /memories/a/b} in memory), and the permission key is
 * computed from that canonical call, so the key names the target the tool runs on.
 *
 * <p>Construct via {@link #newBuilder(Tool)}; the builder requires the tool and a category, and
 * defaults the permission-key extractor to {@code ToolPermissionKey.of(tool.name())}, or to the
 * canonical path when a path argument is declared, and the visibility predicate to "always
 * visible".
 *
 * @param tool the underlying core tool; non-null
 * @param category the tool's classification axis; non-null
 * @param permissionKeyExtractor function from the canonical call's arguments to the permission key;
 *     non-null
 * @param visibility predicate deciding whether the tool is advertised to the model for a given
 *     turn; non-null
 * @param pathArgument the argument naming the path the tool touches, if any; non-null
 * @param timeoutResolver function from a call's arguments to an optional per-call timeout override,
 *     clamped by the dispatcher to {@code [SessionLimits.toolTimeoutDefault(),
 *     SessionLimits.effectiveMaxToolTimeout()]}; non-null
 * @param concurrencySafe whether calls to this tool may run concurrently with other
 *     concurrency-safe calls emitted in the same model turn, bounded by {@link
 *     com.standardapplied.helios.session.SessionLimits#maxConcurrentToolCalls()}. Defaults to
 *     {@code false} (fail-safe); built-in stateless read tools ({@code Read}, {@code Grep}, {@code
 *     Glob}, {@code LS}, {@code MemoryRead}) and {@code Agent} subagents opt in
 */
public record ToolBinding(
    Tool tool,
    ToolCategory category,
    Function<Map<String, Object>, ToolPermissionKey> permissionKeyExtractor,
    Predicate<ToolVisibilityContext> visibility,
    Optional<PathArgument> pathArgument,
    Function<Map<String, Object>, Optional<Duration>> timeoutResolver,
    boolean concurrencySafe) {

  /**
   * Canonical constructor.
   *
   * @throws NullPointerException if any argument is null
   */
  public ToolBinding {
    Objects.requireNonNull(tool, "tool must not be null");
    Objects.requireNonNull(category, "category must not be null");
    Objects.requireNonNull(permissionKeyExtractor, "permissionKeyExtractor must not be null");
    Objects.requireNonNull(visibility, "visibility must not be null");
    Objects.requireNonNull(pathArgument, "pathArgument must not be null");
    Objects.requireNonNull(timeoutResolver, "timeoutResolver must not be null");
  }

  /**
   * The bound tool's name. Convenience for callers that don't care about the rest of the tool.
   *
   * @return non-blank name
   */
  public String name() {
    return tool.name();
  }

  /**
   * The call as it runs and the permission key it is authorised on. Without a path argument the
   * call is unchanged. With one, the argument's value, or its default when absent or empty, is
   * replaced by its canonical spelling, and the key is computed from that canonical call.
   *
   * @param call the call as the {@code PreToolUse} hooks left it; non-null
   * @return the canonical call and its key
   * @throws NullPointerException if {@code call} is null, or the extractor returns null
   * @throws IllegalArgumentException if a required path argument is absent or empty, or the path
   *     argument is not a string (an explicit JSON {@code null} included)
   * @throws RuntimeException whatever the path space throws for a path that names no target
   */
  public CanonicalCall canonicalize(ToolCall call) {
    Objects.requireNonNull(call, "call must not be null");
    var canonical = pathArgument.map(path -> path.canonicalize(call)).orElse(call);
    var key = permissionKeyExtractor.apply(canonical.arguments());
    return new CanonicalCall(
        canonical, Objects.requireNonNull(key, "permissionKeyExtractor returned null"));
  }

  /**
   * Decide whether the tool is advertised to the model for the given turn. Visibility decides what
   * a turn advertises, not what may run: a hidden tool the model names still runs. To refuse a
   * call, use a deny rule or a {@code PreToolUse} hook's {@code Block}.
   *
   * @param ctx the visibility context; non-null
   * @return {@code true} if the tool should appear in the model's tool list
   * @throws NullPointerException if {@code ctx} is null
   */
  public boolean visible(ToolVisibilityContext ctx) {
    Objects.requireNonNull(ctx, "ctx must not be null");
    return visibility.test(ctx);
  }

  /**
   * Resolve a per-call timeout requested by {@code call}'s arguments, if any. The dispatcher clamps
   * a present duration to {@code [SessionLimits.toolTimeoutDefault(),
   * SessionLimits.effectiveMaxToolTimeout()]}, so a resolver can extend the outer watchdog up to
   * {@code maxToolTimeout} without shrinking it below {@code toolTimeoutDefault}.
   *
   * @param call the call as it will run; non-null
   * @return the requested timeout, or empty to use the session's default per-tool timeout
   * @throws NullPointerException if {@code call} is null or the resolver returns null
   * @throws IllegalArgumentException if the resolver returns a non-positive duration
   */
  public Optional<Duration> resolveTimeout(ToolCall call) {
    Objects.requireNonNull(call, "call must not be null");
    var resolved =
        Objects.requireNonNull(
            timeoutResolver.apply(call.arguments()), "timeoutResolver returned null");
    resolved.ifPresent(duration -> Validate.positiveDuration("timeout", duration));
    return resolved;
  }

  /**
   * Start building a binding for the given tool.
   *
   * @param tool the tool; non-null
   * @return a fresh builder
   * @throws NullPointerException if {@code tool} is null
   */
  public static Builder newBuilder(Tool tool) {
    return new Builder(tool);
  }

  /**
   * Start a builder seeded with this binding's configuration so callers can override individual
   * properties (such as {@link Builder#withConcurrencySafe(boolean)}) without repeating the rest.
   *
   * @return a builder pre-populated from this binding
   */
  public Builder toBuilder() {
    var builder =
        new Builder(tool)
            .withCategory(category)
            .withPermissionKeyExtractor(permissionKeyExtractor)
            .withVisibility(visibility)
            .withTimeoutResolver(timeoutResolver)
            .withConcurrencySafe(concurrencySafe);
    pathArgument.ifPresent(builder::withPathArgument);
    return builder;
  }

  /**
   * A call as it runs, with the permission key it is authorised on.
   *
   * @param call the call with its path argument, if any, canonical; non-null
   * @param key the permission key computed from {@code call}; non-null
   */
  public record CanonicalCall(ToolCall call, ToolPermissionKey key) {

    /**
     * Canonical constructor.
     *
     * @throws NullPointerException if either argument is null
     */
    public CanonicalCall {
      Objects.requireNonNull(call, "call must not be null");
      Objects.requireNonNull(key, "key must not be null");
    }
  }

  /**
   * The argument naming the path a tool touches.
   *
   * @param name the argument's name; non-blank
   * @param defaultValue the path used when the argument is absent or empty; empty when the argument
   *     is required; non-null
   * @param space the namespace the path names a target in; non-null
   * @param contentRulesOf the tools whose content a walk below this path returns, and so whose DENY
   *     and ASK rules also withhold its entries; non-null
   */
  public record PathArgument(
      String name, Optional<String> defaultValue, PathSpace space, Set<String> contentRulesOf) {

    /**
     * Canonical constructor; copies {@code contentRulesOf}.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code name} is blank
     */
    public PathArgument {
      Validate.notBlank("name", name);
      Objects.requireNonNull(defaultValue, "defaultValue must not be null");
      Objects.requireNonNull(space, "space must not be null");
      contentRulesOf =
          Set.copyOf(Objects.requireNonNull(contentRulesOf, "contentRulesOf must not be null"));
    }

    /**
     * A path argument the call must carry.
     *
     * @param name the argument's name; non-blank
     * @param space the namespace it names a target in; non-null
     * @return the argument
     */
    public static PathArgument required(String name, PathSpace space) {
      return new PathArgument(name, Optional.empty(), space, Set.of());
    }

    /**
     * A path argument that takes {@code defaultValue} when absent or empty.
     *
     * @param name the argument's name; non-blank
     * @param defaultValue the path used in its absence; non-null
     * @param space the namespace it names a target in; non-null
     * @return the argument
     */
    public static PathArgument optional(String name, String defaultValue, PathSpace space) {
      return new PathArgument(name, Optional.of(defaultValue), space, Set.of());
    }

    /**
     * This argument, with the tools whose content a walk below it returns, and so whose DENY and
     * ASK rules also withhold its entries.
     *
     * @param toolNames the tools' names; non-null
     * @return a new argument
     */
    public PathArgument withContentRulesOf(String... toolNames) {
      return new PathArgument(name, defaultValue, space, Set.of(toolNames));
    }

    private ToolCall canonicalize(ToolCall call) {
      var value = call.arguments().get(name);
      var requested =
          !call.arguments().containsKey(name) || "".equals(value)
              ? defaultValue.orElseThrow(
                  () -> new IllegalArgumentException("'" + name + "' is required"))
              : value;
      if (!(requested instanceof String path)) {
        throw new IllegalArgumentException("'" + name + "' must be a string");
      }
      var arguments = new LinkedHashMap<>(call.arguments());
      arguments.put(name, space.canonical(path));
      return new ToolCall(call.id(), call.name(), arguments);
    }
  }

  /** Mutable builder for {@link ToolBinding}. */
  public static final class Builder {

    private final Tool tool;
    private ToolCategory category;
    private Function<Map<String, Object>, ToolPermissionKey> permissionKeyExtractor;
    private Predicate<ToolVisibilityContext> visibility = ctx -> true;
    private Optional<PathArgument> pathArgument = Optional.empty();
    private Function<Map<String, Object>, Optional<Duration>> timeoutResolver =
        args -> Optional.empty();
    private boolean concurrencySafe;

    private Builder(Tool tool) {
      this.tool = Objects.requireNonNull(tool, "tool must not be null");
    }

    /**
     * Set the category. Required.
     *
     * @param category non-null category
     * @return this builder
     * @throws NullPointerException if {@code category} is null
     */
    public Builder withCategory(ToolCategory category) {
      this.category = Objects.requireNonNull(category, "category must not be null");
      return this;
    }

    /**
     * Set the permission-key extractor, applied to the canonical call's arguments. Defaults to
     * {@code args -> ToolPermissionKey.of(name)}, the tool name with empty canonical args, or with
     * a {@link #withPathArgument path argument} to the argument's canonical path.
     *
     * @param extractor non-null function
     * @return this builder
     * @throws NullPointerException if {@code extractor} is null
     */
    public Builder withPermissionKeyExtractor(
        Function<Map<String, Object>, ToolPermissionKey> extractor) {
      this.permissionKeyExtractor = Objects.requireNonNull(extractor, "extractor must not be null");
      return this;
    }

    /**
     * Set the predicate deciding on which turns the tool is advertised to the model. Defaults to
     * every turn. It decides what a turn advertises, not what may run: a hidden tool the model
     * names still runs; refuse a call with a deny rule or a {@code PreToolUse} hook's {@code
     * Block}.
     *
     * @param visibility non-null predicate
     * @return this builder
     * @throws NullPointerException if {@code visibility} is null
     */
    public Builder withVisibility(Predicate<ToolVisibilityContext> visibility) {
      this.visibility = Objects.requireNonNull(visibility, "visibility must not be null");
      return this;
    }

    /**
     * Declare the argument naming the path the tool touches; see {@link ToolBinding#canonicalize}.
     *
     * @param pathArgument non-null argument
     * @return this builder
     * @throws NullPointerException if {@code pathArgument} is null
     */
    public Builder withPathArgument(PathArgument pathArgument) {
      this.pathArgument =
          Optional.of(Objects.requireNonNull(pathArgument, "pathArgument must not be null"));
      return this;
    }

    /**
     * Set the function resolving an optional per-call timeout from a call's arguments. Defaults to
     * returning {@link Optional#empty()} so every call uses {@code
     * SessionLimits.toolTimeoutDefault()}. Any present duration returned by the resolver is clamped
     * by the dispatcher to {@code [SessionLimits.toolTimeoutDefault(),
     * SessionLimits.effectiveMaxToolTimeout()]} (never shrinking below the default).
     *
     * @param timeoutResolver non-null function returning a non-null optional of a positive duration
     * @return this builder
     * @throws NullPointerException if {@code timeoutResolver} is null
     */
    public Builder withTimeoutResolver(
        Function<Map<String, Object>, Optional<Duration>> timeoutResolver) {
      this.timeoutResolver =
          Objects.requireNonNull(timeoutResolver, "timeoutResolver must not be null");
      return this;
    }

    /**
     * Declare whether calls to this tool may run concurrently with other concurrency-safe calls
     * emitted in the same model turn. Defaults to {@code false} (fail-safe) so stateful or
     * order-dependent tools never race unexpectedly. Built-in stateless read tools ({@code Read},
     * {@code Grep}, {@code Glob}, {@code LS}, {@code MemoryRead}) and {@code Agent} subagents set
     * this to {@code true}; custom thread-safe, side-effect-free tools can opt in the same way.
     *
     * @param concurrencySafe {@code true} if concurrent execution within a turn is safe
     * @return this builder
     */
    public Builder withConcurrencySafe(boolean concurrencySafe) {
      this.concurrencySafe = concurrencySafe;
      return this;
    }

    /**
     * Build the immutable binding.
     *
     * @return the binding
     * @throws IllegalStateException if {@code category} was never set
     */
    public ToolBinding build() {
      if (category == null) {
        throw new IllegalStateException("category is required");
      }
      var extractor = permissionKeyExtractor == null ? defaultExtractor() : permissionKeyExtractor;
      return new ToolBinding(
          tool, category, extractor, visibility, pathArgument, timeoutResolver, concurrencySafe);
    }

    private Function<Map<String, Object>, ToolPermissionKey> defaultExtractor() {
      var name = tool.name();
      return pathArgument
          .<Function<Map<String, Object>, ToolPermissionKey>>map(
              path -> args -> new ToolPermissionKey(name, (String) args.get(path.name())))
          .orElse(args -> ToolPermissionKey.of(name));
    }
  }
}
