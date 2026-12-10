package com.streamarr.server.services.subtitle;

import com.streamarr.server.services.filepath.FilepathCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class FolderEntries {

  /**
   * The entries of the file's folder whose names are valid UTF-8, in name order, or none when the
   * folder is gone.
   */
  static List<FolderEntry> beside(Path file) {
    return Optional.ofNullable(file.getParent()).map(FolderEntries::of).orElse(List.of());
  }

  // The worker contract names a file in UTF-8, so a file whose name is not valid UTF-8 is no
  // track.
  static Optional<String> utf8NameOf(String filepathUri) {
    try {
      return Optional.of(FilepathCodec.filenameOf(filepathUri));
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
  }

  private static List<FolderEntry> of(Path folder) {
    try (var entries = Files.list(folder)) {
      return entries
          .flatMap(entry -> entryOf(entry).stream())
          .sorted(Comparator.comparing(FolderEntry::name))
          .toList();
    } catch (NoSuchFileException | NotDirectoryException _) {
      return List.of();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Optional<FolderEntry> entryOf(Path path) {
    var filepathUri = FilepathCodec.encode(path);
    return utf8NameOf(filepathUri).map(name -> new FolderEntry(path, filepathUri, name));
  }

  /** A folder entry, its file path URI, and its name read from that URI as UTF-8 (ADR 0012). */
  record FolderEntry(Path path, String filepathUri, String name) {}
}
