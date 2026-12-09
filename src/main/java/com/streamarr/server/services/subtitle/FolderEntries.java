package com.streamarr.server.services.subtitle;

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

  /** The entries of the file's folder in name order, or none when the folder is gone. */
  static List<Path> beside(Path file) {
    return Optional.ofNullable(file.getParent()).map(FolderEntries::of).orElse(List.of());
  }

  private static List<Path> of(Path folder) {
    try (var entries = Files.list(folder)) {
      return entries.sorted(Comparator.comparing(entry -> entry.getFileName().toString())).toList();
    } catch (NoSuchFileException | NotDirectoryException _) {
      return List.of();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
