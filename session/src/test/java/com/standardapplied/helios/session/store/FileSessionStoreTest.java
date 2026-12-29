/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.test.Await;
import com.standardapplied.helios.session.test.SessionLogQueryContract;
import com.standardapplied.helios.session.test.SessionStoreContract;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FileSessionStoreTest extends SessionStoreContract implements SessionLogQueryContract {

  @TempDir Path temp;

  @Override
  protected SessionStore store() {
    return FileSessionStore.of(directory());
  }

  @Override
  public SessionStore queryableStore() {
    return store();
  }

  private Path directory() {
    return temp.resolve("conversations");
  }

  private Path file(FileSessionStore store) {
    return store.path(OWNER, SID);
  }

  @Test
  void eachBatchIsOneLineOfJson() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a")), added(Message.assistant("b"))));
    store.append(OWNER, SID, 2, List.of(replaced(Message.user("s"))));

    var file = file(store);
    var lines = Files.readAllLines(file);
    assertEquals(2, lines.size());
    assertEquals(
        "{\"seq\":3,\"entries\":[" + SessionEntryJson.write(replaced(Message.user("s"))) + "]}",
        lines.get(1));
    assertTrue(Files.readString(file).endsWith("\n"));
  }

  @Test
  void textIsStoredAsUtf8WithOnlyALoneSurrogateEscaped() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("é 😀 \uD800"))));

    assertTrue(Files.readString(file(store)).contains("é 😀 \\uD800"));
  }

  @Test
  void aTornLastLineIsIgnoredByLoadAndTruncatedByTheNextAppend() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    var file = file(store);
    var whole = Files.readString(file);
    Files.writeString(file, "{\"seq\":2,\"entr", StandardOpenOption.APPEND);

    assertEquals(List.of(Message.user("a")), store.load(OWNER, SID).history());
    assertEquals(1, store.load(OWNER, SID).lastSeq());

    store.append(OWNER, SID, 1, List.of(added(Message.user("b"))));

    var lines = Files.readAllLines(file);
    assertEquals(whole, lines.get(0) + "\n");
    assertEquals(2, lines.size());
    assertEquals(List.of(Message.user("a"), Message.user("b")), store.load(OWNER, SID).history());
  }

  @Test
  void aCorruptLineFailsTheReadNamingTheFileAndTheLine() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    Files.writeString(file(store), "not a batch\n", StandardOpenOption.APPEND);

    assertLineTwoFailsEveryRead(store);
  }

  @Test
  void aLineOfMalformedUtf8FailsTheReadNamingTheFileAndTheLine() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    store.append(OWNER, SID, 1, List.of(added(Message.user("hello"))));
    var file = file(store);
    var bytes = Files.readAllBytes(file);
    bytes[new String(bytes, UTF_8).indexOf("hello")] = (byte) 0xFF;
    Files.write(file, bytes);

    assertLineTwoFailsEveryRead(store);
  }

  @Test
  void aLineThatBreaksTheSequenceFailsTheRead() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    var line =
        SessionEntryJson.write(new SessionEntryJson.Batch(5, List.of(added(Message.user("b")))));
    var file = file(store);
    Files.writeString(file, line + "\n", StandardOpenOption.APPEND);

    var thrown = assertThrows(SessionStoreException.class, () -> store.entries(OWNER, SID));

    assertEquals(
        "session file " + file + " line 2 starts at sequence number 5, expected 2",
        thrown.getMessage());
  }

  @Test
  void onPosixTheDirectoriesAndEachFileAreTheOwnersOnly() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    var file = file(store);

    assertEquals(
        "rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory())));
    assertEquals(
        "rwx------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent().getParent())));
    assertEquals(
        "rwx------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
  }

  @Test
  void withoutPosixAttributesNoPermissionsAreRequested() throws IOException {
    try (var zip = FileSystems.newFileSystem(temp.resolve("store.zip"), Map.of("create", "true"))) {
      assertEquals(0, FileSessionStore.permissions(zip, "rw-------").length);
    }
  }

  @Test
  void aSecondStoreOnTheSameDirectoryIsDetectedAsAnotherWriter() {
    var first = FileSessionStore.of(directory());
    var second = FileSessionStore.of(directory());
    first.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    second.append(OWNER, SID, 1, List.of(added(Message.user("b"))));

    assertThrows(
        SessionConflictException.class,
        () -> first.append(OWNER, SID, 1, List.of(added(Message.user("c")))));
    assertThrows(
        SessionConflictException.class,
        () -> second.append(OWNER, SID, 0, List.of(added(Message.user("c")))));
    first.append(OWNER, SID, 2, List.of(added(Message.user("c"))));

    assertEquals(
        List.of(Message.user("a"), Message.user("b"), Message.user("c")),
        second.load(OWNER, SID).history());
  }

  @Test
  void aFileRecreatedAtTheSameSizeByAnotherStoreIsDetectedAsAnotherWriter() {
    var first = FileSessionStore.of(directory());
    var second = FileSessionStore.of(directory());
    var two = List.of(added(Message.user("a")), added(Message.user("b")));
    var padding = lineLength(two) - lineLength(List.of(added(Message.user(""))));
    first.append(OWNER, SID, 0, List.of(added(Message.user("x".repeat(padding)))));
    var file = file(first);
    var size = file.toFile().length();
    second.delete(OWNER, SID);
    second.append(OWNER, SID, 0, two);
    assertEquals(size, file.toFile().length());

    assertThrows(
        SessionConflictException.class,
        () -> first.append(OWNER, SID, 1, List.of(added(Message.user("c")))));
    assertEquals(two, first.entries(OWNER, SID));
  }

  /**
   * Closing any descriptor of a file releases this process's {@code FileLock} on it, so a read that
   * ran during an append would let another process write: every read, of any store on the
   * directory, waits for the process lock an append holds.
   */
  @Test
  void aReadWaitsForTheProcessLockOnTheSessionsFile() {
    var store = FileSessionStore.of(directory());
    var other = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    var loaded = new CompletableFuture<StoredSession>();
    var listed = new CompletableFuture<List<SessionEntry>>();
    Thread loading;
    Thread listing;
    synchronized (store.lockOf(OWNER, SID)) {
      loading = Thread.ofPlatform().start(() -> loaded.complete(store.load(OWNER, SID)));
      listing = Thread.ofPlatform().start(() -> listed.complete(other.entries(OWNER, SID)));
      Await.until("the load to wait", () -> loading.getState() == Thread.State.BLOCKED);
      Await.until("the listing to wait", () -> listing.getState() == Thread.State.BLOCKED);
      assertFalse(loaded.isDone() || listed.isDone());
    }

    assertEquals(1, Await.value("load", loaded).lastSeq());
    assertEquals(1, Await.value("entries", listed).size());
  }

  @Test
  void entriesAreTheWholeLogAndDeleteRemovesOnlyThatOwnersFile() {
    var store = FileSessionStore.of(directory());
    var other = new Principal("acme", "bob");
    var log = List.of(added(Message.user("a")), replaced(Message.user("s")));
    store.append(OWNER, SID, 0, log);
    store.append(other, SID, 0, List.of(added(Message.user("bob"))));

    assertEquals(log, store.entries(OWNER, SID));
    assertTrue(store.delete(OWNER, SID));
    assertFalse(Files.exists(file(store)));
    assertFalse(store.delete(OWNER, SID));
    assertEquals(List.of(), store.entries(OWNER, SID));
    assertEquals(1, store.load(other, SID).lastSeq());
    store.append(OWNER, SID, 0, List.of(added(Message.user("again"))));
    assertEquals(1, store.load(OWNER, SID).lastSeq());
  }

  @Test
  void aRefusedAppendLeavesNoFileToDelete() {
    var store = FileSessionStore.of(directory());

    var refused =
        assertThrows(
            SessionConflictException.class,
            () -> store.append(OWNER, SID, 3, List.of(added(Message.user("a")))));

    assertEquals(
        "session chat-1 was written by another writer: the append expected last sequence number"
            + " 3, the store holds 0",
        refused.getMessage());
    assertFalse(Files.exists(file(store)));
    assertFalse(Files.exists(file(store).getParent()));
    assertFalse(store.delete(OWNER, SID));
  }

  @Test
  void aSessionFileReachedThroughASymbolicLinkIsRefused() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    Files.createDirectories(file.getParent());
    var elsewhere = Files.writeString(temp.resolve("elsewhere.jsonl"), "");
    Files.createSymbolicLink(file, elsewhere);

    var reading = assertThrows(SessionStoreException.class, () -> store.load(OWNER, SID));
    var appending =
        assertThrows(
            SessionStoreException.class,
            () -> store.append(OWNER, SID, 0, List.of(added(Message.user("a")))));
    var deleting = assertThrows(SessionStoreException.class, () -> store.delete(OWNER, SID));

    assertEquals("cannot read session file " + file, reading.getMessage());
    assertEquals("cannot append to session file " + file, appending.getMessage());
    assertEquals("cannot delete session file " + file, deleting.getMessage());
    assertTrue(Files.exists(elsewhere));
    assertEquals("", Files.readString(elsewhere));
  }

  @Test
  void sessionFileDirectlyRefusesSymlinkedOwnerDirectoryOnReadAndAppend() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    var elsewhere = Files.createDirectories(temp.toRealPath().resolve("elsewhere-direct"));
    var target = Files.writeString(elsewhere.resolve(file.getFileName()), "");
    Files.createDirectories(file.getParent().getParent());
    Files.createSymbolicLink(file.getParent(), elsewhere);
    var sessionFile = new SessionFile(file, new FileAttribute<?>[0]);

    var readError = assertThrows(SessionStoreException.class, sessionFile::read);
    var appendError =
        assertThrows(
            SessionStoreException.class,
            () -> sessionFile.append(SID, 0, List.of(added(Message.user("a")))));

    assertTrue(readError.getMessage().contains("outside its owner directory"));
    assertTrue(appendError.getMessage().contains("outside its owner directory"));
    assertEquals("", Files.readString(target));
  }

  @Test
  void symlinkedTenantOrSubjectDirectoriesAreRefused() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    var elsewhere = Files.createDirectories(temp.resolve("elsewhere-dir"));
    Files.createSymbolicLink(file.getParent().getParent(), elsewhere);

    assertThrows(SessionStoreException.class, () -> store.load(OWNER, SID));
    assertThrows(
        SessionStoreException.class,
        () -> store.append(OWNER, SID, 0, List.of(added(Message.user("a")))));
    assertThrows(SessionStoreException.class, () -> store.delete(OWNER, SID));

    Files.delete(file.getParent().getParent());
    Files.createDirectories(file.getParent().getParent());
    Files.createSymbolicLink(file.getParent(), elsewhere);

    assertThrows(SessionStoreException.class, () -> store.load(OWNER, SID));
    assertThrows(
        SessionStoreException.class,
        () -> store.append(OWNER, SID, 0, List.of(added(Message.user("a")))));
    assertThrows(SessionStoreException.class, () -> store.delete(OWNER, SID));
  }

  @Test
  void aSessionFileWhoseParentCannotBeCreatedFailsAppend() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    Files.writeString(file.getParent().getParent(), "occupied");

    var thrown =
        assertThrows(
            SessionStoreException.class,
            () -> store.append(OWNER, SID, 0, List.of(added(Message.user("a")))));

    assertEquals("cannot append to session file " + file, thrown.getMessage());
  }

  @Test
  void aSessionFileThatCannotBeDeletedFailsTheDelete() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    Files.createDirectories(file.resolve("child"));

    var thrown = assertThrows(SessionStoreException.class, () -> store.delete(OWNER, SID));

    assertEquals("cannot delete session file " + file, thrown.getMessage());
    assertInstanceOf(IOException.class, thrown.getCause());
  }

  @Test
  void aDirectoryThatCannotBeCreatedFailsTheStore() throws IOException {
    var occupied = Files.writeString(temp.resolve("occupied"), "a file");

    var thrown = assertThrows(SessionStoreException.class, () -> FileSessionStore.of(occupied));

    assertEquals("cannot create session directory " + occupied, thrown.getMessage());
  }

  @Test
  void anExistingDirectoryIsUsedAsItIs() throws IOException {
    Files.createDirectories(directory());
    Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwxr-x---"));

    FileSessionStore.of(directory()).append(OWNER, SID, 0, List.of(added(Message.user("a"))));

    assertEquals(
        "rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory())));
    assertEquals(1, FileSessionStore.of(directory()).load(OWNER, SID).lastSeq());
  }

  @Test
  void aDirectoryGroupOrOthersCanWriteIsRefused() throws IOException {
    Files.createDirectories(directory());
    for (var permissions : List.of("rwxrwx---", "rwx---rwx")) {
      Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString(permissions));

      var thrown =
          assertThrows(SessionStoreException.class, () -> FileSessionStore.of(directory()));

      assertEquals(
          "session directory "
              + directory()
              + " is "
              + permissions
              + ": give FileSessionStore a directory that only its user can write",
          thrown.getMessage());
    }
  }

  @Test
  void aFileNamedOnDiskUnlikeItsSessionIsRefused() {
    var path = directory().resolve("Chat.jsonl");

    var thrown =
        assertThrows(
            SessionStoreException.class,
            () -> SessionFile.requireNamed(path, directory().resolve("chat.jsonl")));

    assertEquals(
        "session file " + path + " is named chat.jsonl on disk, another session's file",
        thrown.getMessage());
  }

  @Test
  void aFileResolvingOutsideItsOwnerDirectoryIsRefused() {
    var path = directory().resolve("a").resolve("b").resolve("chat.jsonl");
    var elsewhere = temp.resolve("elsewhere").resolve("chat.jsonl");

    var thrown =
        assertThrows(SessionStoreException.class, () -> SessionFile.requireNamed(path, elsewhere));

    assertEquals(
        "session file " + path + " resolves to " + elsewhere + ", outside its owner directory",
        thrown.getMessage());
  }

  @Test
  void aFileHoldingOnlyATornLineLoadsEmpty() throws IOException {
    var store = FileSessionStore.of(directory());
    var file = file(store);
    Files.createDirectories(
        file.getParent(),
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    Files.write(file, "{\"seq\":1".getBytes(UTF_8));

    assertEquals(new StoredSession(SID, 0, List.of()), store.load(OWNER, SID));
    store.append(OWNER, SID, 0, List.of(added(Message.user("a"))));
    assertEquals(1, Files.readAllLines(file).size());
  }

  @Test
  void principalsWithPathCharactersAreSafelyPartitioned() {
    var store = FileSessionStore.of(directory());
    var exotic = new Principal("../tenant/a:b", "..\\user/c?d");
    store.append(exotic, SID, 0, List.of(added(Message.user("safe"))));

    var file = store.path(exotic, SID);
    assertTrue(file.startsWith(directory()));
    assertEquals(List.of(Message.user("safe")), store.load(exotic, SID).history());
  }

  @Test
  void listSessionsSkipsNonJsonlOrInvalidFilesAndRefusesSymlinks() throws IOException {
    var store = FileSessionStore.of(directory());
    store.append(OWNER, SID, 0, List.of(added(Message.user("hello"))));
    var ownerDir = file(store).getParent();
    Files.writeString(ownerDir.resolve("notes.txt"), "ignored");
    Files.writeString(ownerDir.resolve(".hidden.jsonl"), "ignored");
    Files.createDirectories(ownerDir.resolve("subdir.jsonl"));

    var listed = store.listSessions(OWNER, 10);
    assertEquals(1, listed.size());
    assertEquals(SID, listed.getFirst().sessionId());

    var elsewhere = Files.writeString(temp.resolve("link-target.jsonl"), "");
    Files.createSymbolicLink(ownerDir.resolve("linked.jsonl"), elsewhere);
    assertThrows(SessionStoreException.class, () -> store.listSessions(OWNER, 10));
    assertThrows(
        SessionStoreException.class,
        () -> store.search(OWNER, java.util.Optional.empty(), "hello", 10));
  }

  /** Both a load and another store's append fail, naming the file and line 2. */
  private void assertLineTwoFailsEveryRead(FileSessionStore store) {
    var other = FileSessionStore.of(directory());
    var file = file(store);

    var thrown = assertThrows(SessionStoreException.class, () -> store.load(OWNER, SID));
    var appending =
        assertThrows(
            SessionStoreException.class,
            () -> other.append(OWNER, SID, 2, List.of(added(Message.user("b")))));

    assertEquals("session file " + file + " line 2 is not a batch", thrown.getMessage());
    assertEquals(thrown.getMessage(), appending.getMessage());
  }

  private static int lineLength(List<SessionEntry> entries) {
    return SessionEntryJson.write(new SessionEntryJson.Batch(1, entries)).length();
  }
}
