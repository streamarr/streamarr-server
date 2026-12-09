package com.streamarr.server.services.subtitle;

import com.google.common.io.MoreFiles;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.properties.SubtitleProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Stores subtitle documents and fonts on disk under {@code subtitle.storage-path}, one folder per
 * subtitle extraction attempt inside one folder per media file. Files never live in PostgreSQL.
 */
@Component
public class SubtitleDocumentStore {

  private final Path root;

  public SubtitleDocumentStore(@NonNull SubtitleProperties properties) {
    this.root = Path.of(properties.storagePath());
  }

  /**
   * Creates the file in the attempt's folder and opens it for writing. Throws {@link
   * UncheckedIOException} when the attempt already wrote the file or the file cannot be created.
   * The caller closes the stream.
   */
  public OutputStream create(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    try {
      Files.createDirectories(folderPath(folder));
      return Files.newOutputStream(
          pathOf(folder, file), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to create " + file + " of " + folder, e);
    }
  }

  /**
   * Opens the attempt's file for reading, or answers empty when the attempt's folder holds no such
   * file. The caller closes the stream.
   */
  public Optional<InputStream> open(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    try {
      return Optional.of(Files.newInputStream(pathOf(folder, file)));
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to open " + file + " of " + folder, e);
    }
  }

  /**
   * Whether the folder of the extraction's attempt holds the WebVTT document of every extracted
   * track, the original document of every extracted track that names one, and every delivered font.
   * A failed track, a failed font and a failed extraction need no file.
   */
  public boolean holdsEveryFile(SubtitleExtraction extraction) {
    return switch (extraction.outcome()) {
      case SubtitleExtractionOutcome.Failed _ -> true;
      case SubtitleExtractionOutcome.Extracted(var tracks, var fonts) -> {
        var folder = new SubtitleAttemptFolder(extraction.mediaFileId(), extraction.attemptId());
        yield requiredFiles(tracks, fonts)
            .allMatch(file -> Files.isRegularFile(pathOf(folder, file)));
      }
    };
  }

  /**
   * Deletes the attempt's folder with every file in it, without following a symbolic link. Does
   * nothing when the folder does not exist, and leaves the media file's other attempts alone.
   */
  public void deleteAttempt(SubtitleAttemptFolder folder) {
    try {
      MoreFiles.deleteRecursively(folderPath(folder));
    } catch (NoSuchFileException _) {
      // The attempt wrote no file, or an earlier delete removed its folder.
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to delete the attempt folder: " + folder, e);
    }
  }

  /**
   * Lists every attempt folder with its last write, without following a symbolic link. Skips an
   * entry whose name is not an id, and a folder that another delete removes while it lists.
   */
  public List<StoredAttemptFolder> attemptFolders() {
    return idFolders(root).stream().flatMap(SubtitleDocumentStore::attemptFoldersOf).toList();
  }

  /**
   * Deletes each media file folder that holds nothing and whose last write is before the cutoff.
   */
  public void deleteEmptyMediaFileFoldersWrittenBefore(Instant cutoff) {
    idFolders(root).stream()
        .filter(folder -> lastModified(folder).filter(at -> at.isBefore(cutoff)).isPresent())
        .forEach(SubtitleDocumentStore::deleteIfEmpty);
  }

  private static Stream<StoredAttemptFolder> attemptFoldersOf(Path mediaFileFolder) {
    var mediaFileId = UUID.fromString(mediaFileFolder.getFileName().toString());
    return idFolders(mediaFileFolder).stream()
        .flatMap(
            folder ->
                lastModified(folder).stream()
                    .map(
                        at ->
                            new StoredAttemptFolder(
                                new SubtitleAttemptFolder(
                                    mediaFileId, UUID.fromString(folder.getFileName().toString())),
                                at)));
  }

  private static List<Path> idFolders(Path parent) {
    try (var entries = Files.list(parent)) {
      return entries.filter(SubtitleDocumentStore::isIdFolder).toList();
    } catch (NoSuchFileException _) {
      return List.of();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to list " + parent, e);
    }
  }

  private static boolean isIdFolder(Path path) {
    var name = path.getFileName().toString();
    return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && isId(name);
  }

  private static boolean isId(String name) {
    try {
      return UUID.fromString(name).toString().equals(name);
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  private static Optional<Instant> lastModified(Path folder) {
    try {
      return Optional.of(Files.getLastModifiedTime(folder, LinkOption.NOFOLLOW_LINKS).toInstant());
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read the last write of " + folder, e);
    }
  }

  private static void deleteIfEmpty(Path mediaFileFolder) {
    try {
      Files.deleteIfExists(mediaFileFolder);
    } catch (DirectoryNotEmptyException _) {
      // The media file folder still holds an attempt folder or another entry.
    } catch (IOException e) {
      throw new UncheckedIOException(
          "Failed to delete the media file folder " + mediaFileFolder, e);
    }
  }

  private Path pathOf(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    var name =
        switch (file) {
          case SubtitleAttemptFile.WebVttDocument(var trackNumber) ->
              "track-" + trackNumber + ".vtt";
          case SubtitleAttemptFile.OriginalDocument(var trackNumber, var format) ->
              "track-" + trackNumber + extensionOf(format);
          case SubtitleAttemptFile.Font(var streamIndex) -> "font-" + streamIndex;
        };
    return folderPath(folder).resolve(name);
  }

  private static String extensionOf(OriginalDocumentFormat format) {
    return switch (format) {
      case SUBRIP -> ".srt";
      case ASS -> ".ass";
    };
  }

  private Path folderPath(SubtitleAttemptFolder folder) {
    return root.resolve(folder.mediaFileId().toString()).resolve(folder.attemptId().toString());
  }

  private Stream<SubtitleAttemptFile> requiredFiles(
      List<SubtitleTrackResult> tracks, List<SubtitleFont> fonts) {
    return Stream.concat(
        tracks.stream().flatMap(this::filesOfTrack),
        fonts.stream()
            .filter(font -> font.outcome() instanceof SubtitleFontOutcome.Delivered)
            .map(font -> new SubtitleAttemptFile.Font(font.streamIndex())));
  }

  private Stream<SubtitleAttemptFile> filesOfTrack(SubtitleTrackResult result) {
    if (!(result.outcome() instanceof SubtitleTrackOutcome.Extracted extracted)) {
      return Stream.empty();
    }

    var trackNumber = result.track().trackNumber();
    return Stream.<SubtitleAttemptFile>concat(
        Stream.of(new SubtitleAttemptFile.WebVttDocument(trackNumber)),
        extracted.originalDocument().stream()
            .map(format -> new SubtitleAttemptFile.OriginalDocument(trackNumber, format)));
  }
}
