/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.Ids;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Directory-backed {@link ToolOutputSpillover} writing owner-only UTF-8 files. */
final class DirectoryToolOutputSpillover implements ToolOutputSpillover {

  static final ToolOutputSpillover DISABLED = (context, redactedOutput) -> Optional.empty();

  private static final int MAX_PREFIX_CHARS = 64;
  private static final Set<PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rw-------");
  private static final Set<StandardOpenOption> CREATE_NEW_WRITE =
      EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

  private final Path directory;
  private final String referencePrefix;
  private final AtomicLong sequence = new AtomicLong();

  DirectoryToolOutputSpillover(Path directory, String referencePrefix) {
    this.directory = directory;
    this.referencePrefix = referencePrefix;
  }

  @Override
  public Optional<String> spill(SpillContext context, String redactedOutput) {
    Objects.requireNonNull(context, "context must not be null");
    Objects.requireNonNull(redactedOutput, "redactedOutput must not be null");
    try {
      Files.createDirectories(directory);
      var base =
          sanitize(context.sessionId())
              + "-"
              + String.format(Locale.ROOT, "%04d", sequence.incrementAndGet());
      var file = writeUnique(base, redactedOutput.getBytes(StandardCharsets.UTF_8));
      return Optional.of(formatReference(file));
    } catch (IOException e) {
      throw new UncheckedIOException("failed to spill tool output to " + directory, e);
    }
  }

  private Path writeUnique(String base, byte[] bytes) throws IOException {
    var candidate = directory.resolve(base + ".txt");
    try {
      writeNewFile(candidate, bytes);
      return candidate;
    } catch (FileAlreadyExistsException ignored) {
      var unique = directory.resolve(base + "-" + Ids.newId() + ".txt");
      writeNewFile(unique, bytes);
      return unique;
    }
  }

  private void writeNewFile(Path file, byte[] bytes) throws IOException {
    var posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
    try (var channel =
        posix
            ? Files.newByteChannel(
                file, CREATE_NEW_WRITE, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
            : Files.newByteChannel(file, CREATE_NEW_WRITE)) {
      var buffer = ByteBuffer.wrap(bytes);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
    }
  }

  private String formatReference(Path file) {
    if (referencePrefix == null) {
      return file.toAbsolutePath().toString();
    }
    var fileName = file.getFileName().toString();
    return "/".equals(referencePrefix) ? "/" + fileName : referencePrefix + "/" + fileName;
  }

  private static String sanitize(String sessionId) {
    var sb = new StringBuilder(Math.min(sessionId.length(), MAX_PREFIX_CHARS));
    for (var i = 0; i < sessionId.length() && sb.length() < MAX_PREFIX_CHARS; i++) {
      var c = sessionId.charAt(i);
      if (isSafeChar(c)) {
        sb.append(c);
      } else {
        sb.append('_');
      }
    }
    var start = 0;
    while (start < sb.length() && sb.charAt(start) == '.') {
      start++;
    }
    var cleaned = sb.substring(start);
    return cleaned.isEmpty() ? "session" : cleaned;
  }

  private static boolean isSafeChar(char c) {
    return (c >= 'a' && c <= 'z')
        || (c >= 'A' && c <= 'Z')
        || (c >= '0' && c <= '9')
        || c == '.'
        || c == '_'
        || c == '-';
  }
}
