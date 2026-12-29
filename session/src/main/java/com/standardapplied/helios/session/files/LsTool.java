/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.files;

import com.standardapplied.helios.core.tool.ParameterType;
import com.standardapplied.helios.core.tool.Tool;
import com.standardapplied.helios.core.tool.ToolContext;
import com.standardapplied.helios.core.tool.ToolParameter;
import com.standardapplied.helios.core.tool.ToolResult;
import com.standardapplied.helios.session.tools.ToolArgs;
import com.standardapplied.helios.session.tools.ToolBinding;
import com.standardapplied.helios.session.tools.ToolCategory;
import com.standardapplied.helios.session.tools.Withholding;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Built-in {@code LS} tool. Lists the immediate entries of a workspace directory, sorted
 * directories-first, name-ascending.
 *
 * <p>Arguments:
 *
 * <ul>
 *   <li>{@code path} (optional, default {@code "."}) — workspace-relative or absolute directory
 *       path.
 * </ul>
 *
 * <p>Hidden entries (names starting with {@code "."}) are included; symlinks are reported as {@code
 * "@"} entries without following them. Output is plain text, one entry per line, with a trailing
 * {@code "/"} for directories.
 *
 * <p>The {@code path} is the canonical one the call was authorised on ({@link
 * WorkspaceRoot#resolveCanonical(String)}). An entry that an {@code LS} DENY rule matches, or an
 * ASK rule unless the listing was approved through one, is withheld without asking, keyed by its
 * own path or, for a symlink, by the target it resolves to, and the output ends with {@code
 * [withheld by permission policy: <count>]}. An entry whose metadata cannot be read is withheld
 * when its own path is denied; otherwise the listing fails without naming it, since a symlink's
 * target could not be checked.
 */
public final class LsTool {

  /** The stable tool name advertised to the model. */
  public static final String NAME = "LS";

  private LsTool() {}

  /**
   * Build a tool binding bound to the given workspace.
   *
   * @param workspace the path-jail workspace; non-null
   * @return a ready-to-register binding
   * @throws NullPointerException if {@code workspace} is null
   */
  public static ToolBinding binding(WorkspaceRoot workspace) {
    Objects.requireNonNull(workspace, "workspace must not be null");
    var tool =
        Tool.newBuilder()
            .withName(NAME)
            .withDescription(
                "Lists the immediate entries of a directory in the workspace, "
                    + "directories first, then files. Hidden entries included.")
            .withParameters(
                List.of(
                    ToolParameter.newBuilder()
                        .withName("path")
                        .withType(ParameterType.STRING)
                        .withDescription(
                            "Workspace-relative or absolute directory path. Defaults to '.'.")
                        .withRequired(false)
                        .build()))
            .withExecutor((args, ctx) -> execute(ctx, workspace, args))
            .build();
    return ToolBinding.newBuilder(tool)
        .withCategory(ToolCategory.READ)
        .withPathArgument(ToolBinding.PathArgument.optional("path", ".", workspace))
        .withConcurrencySafe(true)
        .build();
  }

  private static ToolResult execute(
      ToolContext ctx, WorkspaceRoot workspace, Map<String, Object> args) {
    var pathArg = ToolArgs.pathArg(args);
    try {
      var resolved = workspace.resolveCanonical(pathArg);
      if (!workspace.attributes(resolved).isDirectory()) {
        return ToolResult.failure("LS: not a directory: " + workspace.relativize(resolved));
      }
      var entries = new ArrayList<Entry>();
      var withholding = Withholding.of(ctx);
      try (var stream = workspace.newDirectoryStream(resolved)) {
        for (Path entry : stream) {
          ctx.cancellation().throwIfCancelled();
          BasicFileAttributes attributes;
          try {
            attributes = workspace.attributes(entry);
          } catch (IOException uninspectable) {
            if (withholding.withholds(workspace.spell(entry))) {
              continue;
            }
            throw new IOException("could not inspect a directory entry", uninspectable);
          }
          if (!withholding.withholds(key(workspace, entry, attributes))) {
            entries.add(Entry.of(entry, attributes));
          }
        }
      } catch (DirectoryIteratorException e) {
        throw e.getCause();
      }
      entries.sort(
          Comparator.<Entry>comparingInt(e -> e.kind.ordinal()).thenComparing(e -> e.name));
      var out = new StringBuilder();
      for (var entry : entries) {
        out.append(entry.render()).append('\n');
      }
      return ToolResult.success(out.append(withholding.note()).toString());
    } catch (WorkspaceRoot.WorkspaceEscapeException e) {
      return ToolResult.failure("LS: " + e.getMessage());
    } catch (IOException e) {
      return ToolResult.failure("LS: I/O error listing " + pathArg + ": " + e.getMessage());
    }
  }

  /**
   * The canonical key of a listed entry: its own path, or for a symlink the real target it resolves
   * to, falling back to its own path when the target is dangling, looping or outside a strict
   * workspace. The target is resolved from the entry itself, not from its spelling, because an
   * entry of an outside directory in a trusted workspace is spelled by an absolute path that {@link
   * WorkspaceRoot#canonical(String)} refuses.
   */
  private static String key(WorkspaceRoot workspace, Path entry, BasicFileAttributes attributes) {
    var own = workspace.spell(entry);
    if (!attributes.isSymbolicLink()) {
      return own;
    }
    try {
      return workspace.spell(workspace.resolveCanonical(entry.toRealPath().toString()));
    } catch (IOException | WorkspaceRoot.WorkspaceEscapeException unresolvable) {
      return own;
    }
  }

  private record Entry(EntryKind kind, String name) {
    static Entry of(Path p, BasicFileAttributes attributes) {
      var name = p.getFileName().toString();
      EntryKind kind;
      if (attributes.isSymbolicLink()) {
        kind = EntryKind.SYMLINK;
      } else if (attributes.isDirectory()) {
        kind = EntryKind.DIRECTORY;
      } else {
        kind = EntryKind.FILE;
      }
      return new Entry(kind, name);
    }

    String render() {
      return switch (kind) {
        case DIRECTORY -> name + "/";
        case SYMLINK -> name + "@";
        case FILE -> name;
      };
    }
  }

  private enum EntryKind {
    DIRECTORY,
    FILE,
    SYMLINK
  }
}
