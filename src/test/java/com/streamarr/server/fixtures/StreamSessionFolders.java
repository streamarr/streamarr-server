package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * Finds stream sessions' folders in a segment folder. A folder's name does not tell which stream
 * session it belongs to, so a test finds the folder by what an upload created.
 */
public final class StreamSessionFolders {

  private StreamSessionFolders() {}

  public static List<Path> in(Path segmentFolder) {
    try (var entries = Files.list(segmentFolder)) {
      return entries.filter(Files::isDirectory).toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Path onlyIn(Path segmentFolder) {
    return only(in(segmentFolder));
  }

  /** Runs the upload and returns the one folder that it created. */
  public static Path createdBy(Path segmentFolder, Runnable upload) {
    var earlier = in(segmentFolder);
    upload.run();
    return only(in(segmentFolder).stream().filter(Predicate.not(earlier::contains)).toList());
  }

  private static Path only(List<Path> folders) {
    assertThat(folders).as("the one stream session's folder").hasSize(1);
    return folders.getFirst();
  }
}
