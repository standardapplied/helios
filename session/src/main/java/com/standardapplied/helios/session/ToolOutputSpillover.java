/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.Validate;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;

/**
 * Sink for oversized tool outputs that exceed {@link SessionLimits#maxToolResultChars()}.
 *
 * <p>When a tool result's text is longer than {@code maxToolResultChars}, the agent loop
 * middle-truncates it before appending it to conversation history. If a spillover is configured via
 * {@link SessionOptions.Builder#withToolOutputSpillover(ToolOutputSpillover)}, the loop hands the
 * full <em>already-redacted</em> output to {@link #spill(SpillContext, String)} and, when a
 * non-blank reference is returned, includes {@code ; full output: <reference>} inside the
 * truncation marker so the model can inspect specific slices on demand without re-running the tool.
 *
 * <p>Secrets registered in the session's {@link
 * com.standardapplied.helios.core.common.SecretRegistry} are redacted before {@code spill} is
 * called, and the returned reference is redacted before entering conversation history.
 */
@FunctionalInterface
public interface ToolOutputSpillover {

  /**
   * Persist {@code redactedOutput} and return a model-facing reference (such as a file path or
   * URI), or {@link Optional#empty()} to omit any reference from the truncation marker.
   *
   * @param context metadata identifying the session, run, turn and tool call; non-null
   * @param redactedOutput the full, already-redacted tool output text; non-null
   * @return optional reference to include in the truncation marker
   */
  Optional<String> spill(SpillContext context, String redactedOutput);

  /**
   * Returns the shared no-op spillover (the default on {@link SessionOptions}). Oversized tool
   * outputs are truncated without spilling.
   *
   * @return disabled spillover singleton
   */
  static ToolOutputSpillover disabled() {
    return DirectoryToolOutputSpillover.DISABLED;
  }

  /**
   * Spill oversized outputs as UTF-8 {@code .txt} files inside {@code directory}, returning each
   * file's absolute path as the model-facing reference. On POSIX filesystems, files are created
   * with owner-only permissions ({@code 0600}) and {@link StandardOpenOption#CREATE_NEW} so
   * existing files or symlinks are never overwritten. Thread-safe across concurrent sessions.
   *
   * @param directory target directory (created if absent when spilling); non-null
   * @return spillover writing to {@code directory}
   * @throws NullPointerException if {@code directory} is null
   */
  static ToolOutputSpillover toDirectory(Path directory) {
    Objects.requireNonNull(directory, "directory must not be null");
    return new DirectoryToolOutputSpillover(directory.toAbsolutePath().normalize(), null);
  }

  /**
   * Spill oversized outputs as UTF-8 {@code .txt} files inside {@code directory}, returning {@code
   * referencePrefix + "/" + fileName} as the model-facing reference. Use this when tools see the
   * directory mounted at a different path (for example inside a container or workspace).
   *
   * @param directory host directory where files are written (created if absent); non-null
   * @param referencePrefix prefix prepended to each spilled filename in the truncation marker;
   *     non-blank
   * @return spillover writing to {@code directory} and reporting paths under {@code
   *     referencePrefix}
   * @throws NullPointerException if {@code directory} or {@code referencePrefix} is null
   * @throws IllegalArgumentException if {@code referencePrefix} is blank
   */
  static ToolOutputSpillover toDirectory(Path directory, String referencePrefix) {
    Objects.requireNonNull(directory, "directory must not be null");
    Validate.notBlank("referencePrefix", referencePrefix);
    return new DirectoryToolOutputSpillover(
        directory.toAbsolutePath().normalize(), normalizePrefix(referencePrefix));
  }

  private static String normalizePrefix(String prefix) {
    var trimmed = prefix.strip();
    while (trimmed.length() > 1 && trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  /**
   * Metadata for one oversized tool output passed to {@link ToolOutputSpillover#spill}.
   *
   * @param sessionId session identifier; non-blank
   * @param runId run identifier; non-blank
   * @param turnIndex 1-based turn index; positive
   * @param toolCallId provider tool-call id; non-blank
   * @param toolName invoked tool's name; non-blank
   * @param maxChars configured {@link SessionLimits#maxToolResultChars()}; positive
   */
  record SpillContext(
      String sessionId,
      String runId,
      long turnIndex,
      String toolCallId,
      String toolName,
      int maxChars) {

    /**
     * Canonical constructor.
     *
     * @throws NullPointerException if any string argument is null
     * @throws IllegalArgumentException if any string argument is blank or numeric argument is not
     *     positive
     */
    public SpillContext {
      Validate.notBlank("sessionId", sessionId);
      Validate.notBlank("runId", runId);
      if (turnIndex <= 0L) {
        throw new IllegalArgumentException("turnIndex must be positive, got " + turnIndex);
      }
      Validate.notBlank("toolCallId", toolCallId);
      Validate.notBlank("toolName", toolName);
      if (maxChars <= 0) {
        throw new IllegalArgumentException("maxChars must be positive, got " + maxChars);
      }
    }
  }
}
