package com.streamarr.server.services.streaming.local;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Deletes a folder and everything in it. A soft link is deleted itself, never what it points to. An
 * entry that a late upload deletes first counts as deleted, so its folder does not stay.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class FolderDeletion {

  private final List<IOException> failures = new ArrayList<>();

  /**
   * Deletes all that it can. If the folder stays, throws the first failure and suppresses others.
   */
  static void deleteRecursively(Path folder) throws IOException {
    var deletion = new FolderDeletion();
    try (var siblings = Files.newDirectoryStream(folder.getParent())) {
      // The store refuses a segment folder without secure directory streams.
      if (!deletion.delete((SecureDirectoryStream<Path>) siblings, folder.getFileName())) {
        throw deletion.firstFailure();
      }
    }
  }

  // Returns whether the entry is gone.
  private boolean delete(SecureDirectoryStream<Path> parent, Path name) {
    try {
      if (isFolder(parent, name)) {
        deleteEntriesOf(parent, name);
        parent.deleteDirectory(name);
      } else {
        parent.deleteFile(name);
      }

      return true;
    } catch (NoSuchFileException _) {
      return true;
    } catch (IOException e) {
      failures.add(e);
      return false;
    }
  }

  private static boolean isFolder(SecureDirectoryStream<Path> parent, Path name)
      throws IOException {
    return parent
        .getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
        .readAttributes()
        .isDirectory();
  }

  private void deleteEntriesOf(SecureDirectoryStream<Path> parent, Path name) throws IOException {
    try (var folder = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
      for (var entry : folder) {
        delete(folder, entry.getFileName());
      }
    } catch (DirectoryIteratorException e) {
      throw e.getCause();
    }
  }

  private IOException firstFailure() {
    var first = failures.getFirst();
    failures.stream().skip(1).forEach(first::addSuppressed);
    return first;
  }
}
