/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.standardapplied.helios.core.common.Principal;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A {@link SessionStore} that keeps each session in a JSON-lines file, {@code
 * <sha256(tenant)>/<sha256(subject)>/<sessionId>.jsonl}, under one directory. Partitioning by the
 * SHA-256 digests of the owner's {@code tenant} and {@code subject} guarantees strict isolation
 * across tenants and subjects while avoiding path-traversal or case-folding collisions on any file
 * system. Each line is one batch, {@code {"seq":<first sequence number>,"entries":[…]}} with each
 * entry in {@link SessionEntryJson}'s form, ended by {@code \n}: a line is the unit of atomicity.
 * On a POSIX file system the root and owner directories are created {@code rwx------} and each file
 * {@code rw-------}, since a conversation is user data, and an existing root directory that group
 * or others can write is refused, since another user could plant a conversation in it. A file is
 * never opened through a symbolic link (either on the file itself or on its owner directories), and
 * one whose name on disk is not its session's (a file system that ignores case gives {@code Chat}
 * and {@code chat} one file) is refused.
 *
 * <p>Every read and write of a session's file holds a lock of this process on it, and {@link
 * #append} also an exclusive {@link java.nio.channels.FileLock}, so a second process writing the
 * same directory is detected, not corrupted. A read takes the process lock because closing any
 * descriptor of a file releases this process's {@code FileLock} on it. {@code append} reads the
 * file's last sequence number under the lock, writes the batch in one write and forces it to the
 * device before it returns. A last line without its {@code \n} is a write that did not finish:
 * {@link #load} ignores it and the next {@code append} truncates it. Any other line that is not a
 * batch, or does not continue the sequence, fails the read, naming the file and the line.
 */
public final class FileSessionStore implements SessionStore, SessionLogQuery {

  /** The locks of this process on session files, shared by every instance and picked by path. */
  private static final Object[] FILE_LOCKS = Stream.generate(Object::new).limit(64).toArray();

  static final String SUFFIX = ".jsonl";

  private final Path directory;
  private final FileAttribute<?>[] dirAttributes;
  private final FileAttribute<?>[] fileAttributes;
  private final FileSessionLogQueries logQueries;

  private FileSessionStore(
      Path directory, FileAttribute<?>[] dirAttributes, FileAttribute<?>[] fileAttributes) {
    this.directory = directory;
    this.dirAttributes = dirAttributes;
    this.fileAttributes = fileAttributes;
    this.logQueries = new FileSessionLogQueries(this);
  }

  /**
   * A store over {@code directory}, created when missing, which no one but its owner may write on a
   * POSIX file system.
   *
   * @param directory the directory holding the session files; non-null
   * @return the store
   * @throws NullPointerException if {@code directory} is null
   * @throws SessionStoreException if the directory cannot be created or resolved, or group or
   *     others can write it
   */
  public static FileSessionStore of(Path directory) {
    Objects.requireNonNull(directory, "directory must not be null");
    var fileSystem = directory.getFileSystem();
    var dirAttributes = permissions(fileSystem, "rwx------");
    try {
      Files.createDirectories(directory, dirAttributes);
      var real = directory.toRealPath();
      if (fileSystem.supportedFileAttributeViews().contains("posix")) {
        var permissions = Files.getPosixFilePermissions(real);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE)
            || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
          throw new SessionStoreException(
              "session directory "
                  + real
                  + " is "
                  + PosixFilePermissions.toString(permissions)
                  + ": give FileSessionStore a directory that only its user can write",
              null);
        }
      }
      return new FileSessionStore(real, dirAttributes, permissions(fileSystem, "rw-------"));
    } catch (IOException e) {
      throw new SessionStoreException("cannot create session directory " + directory, e);
    }
  }

  @Override
  public StoredSession load(Principal owner, String sessionId) {
    var log = read(owner, sessionId);
    return StoredSession.fold(sessionId, log.lastSeq(), log.entries());
  }

  @Override
  public void append(
      Principal owner, String sessionId, long expectedLastSeq, List<SessionEntry> entries) {
    var batch = AppendArguments.batch(owner, sessionId, entries);
    var path = path(owner, sessionId);
    synchronized (lockOf(path)) {
      requireNoSymlinkAncestors("append to", path);
      if (expectedLastSeq == 0) {
        try {
          Files.createDirectories(path.getParent(), dirAttributes);
        } catch (IOException e) {
          throw new SessionStoreException("cannot append to session file " + path, e);
        }
      }
      new SessionFile(path, fileAttributes).append(sessionId, expectedLastSeq, batch);
    }
  }

  /**
   * The session's whole log, in order.
   *
   * @param owner the verified principal owning the session; non-null
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @return the log; empty for a session never written under {@code owner}
   * @throws SessionStoreException if the file cannot be read or holds a line that is not a batch
   */
  public List<SessionEntry> entries(Principal owner, String sessionId) {
    return read(owner, sessionId).entries();
  }

  /**
   * Remove a session's file belonging to {@code owner}.
   *
   * @param owner the verified principal owning the session; non-null
   * @param sessionId the session id; valid per {@link SessionStore#requireValidId}
   * @return whether the file existed
   * @throws SessionStoreException if the file cannot be deleted
   */
  public boolean delete(Principal owner, String sessionId) {
    var path = path(owner, sessionId);
    synchronized (lockOf(path)) {
      requireNoSymlinkAncestors("delete", path);
      try {
        if (Files.isSymbolicLink(path)) {
          throw new SessionStoreException("cannot delete session file " + path, null);
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
          return false;
        }
        SessionFile.requireNamed(path, path.toRealPath());
        return Files.deleteIfExists(path);
      } catch (IOException e) {
        throw new SessionStoreException("cannot delete session file " + path, e);
      }
    }
  }

  @Override
  public List<SessionSummary> listSessions(Principal owner, int limit) {
    return logQueries.listSessions(owner, limit);
  }

  @Override
  public List<SequencedEntry> readSlice(
      Principal owner, String sessionId, long fromSeq, int limit) {
    return logQueries.readSlice(owner, sessionId, fromSeq, limit);
  }

  @Override
  public List<SessionSearchHit> search(
      Principal owner, Optional<String> sessionId, String query, int limit) {
    return logQueries.search(owner, sessionId, query, limit);
  }

  /** The attributes that create a file or directory with {@code permissions}, if POSIX. */
  static FileAttribute<?>[] permissions(FileSystem fileSystem, String permissions) {
    if (!fileSystem.supportedFileAttributeViews().contains("posix")) {
      return new FileAttribute<?>[0];
    }
    return new FileAttribute<?>[] {
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))
    };
  }

  Path ownerDirectory(Principal owner) {
    Objects.requireNonNull(owner, "owner must not be null");
    return directory.resolve(hash(owner.tenant())).resolve(hash(owner.subject()));
  }

  /** Package-private for tests inspecting the partitioned on-disk file layout. */
  Path path(Principal owner, String sessionId) {
    return ownerDirectory(owner).resolve(SessionStore.requireValidId(sessionId) + SUFFIX);
  }

  private SessionFile.Log read(Principal owner, String sessionId) {
    var path = path(owner, sessionId);
    synchronized (lockOf(path)) {
      requireNoSymlinkAncestors("read", path);
      return new SessionFile(path, fileAttributes).read();
    }
  }

  private void requireNoSymlinkAncestors(String action, Path file) {
    var ownerDir = file.getParent();
    var tenantDir = ownerDir.getParent();
    if (Files.isSymbolicLink(tenantDir) || Files.isSymbolicLink(ownerDir)) {
      throw new SessionStoreException("cannot " + action + " session file " + file, null);
    }
  }

  /** This process's lock on the session's file, shared by every store on the same directory. */
  Object lockOf(Principal owner, String sessionId) {
    return lockOf(path(owner, sessionId));
  }

  private static Object lockOf(Path path) {
    return FILE_LOCKS[Math.floorMod(path.hashCode(), FILE_LOCKS.length)];
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }
}
