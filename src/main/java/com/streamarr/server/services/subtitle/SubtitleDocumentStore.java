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
import com.streamarr.server.repositories.ServerSettingsRepository;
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
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Stores subtitle documents and fonts on disk under {@code subtitle.storage-path}, in a folder per
 * attempt, inside a folder per media file, inside a folder that names this database. Files never
 * live in PostgreSQL. Servers with different databases may share the storage path.
 */
@Component
public class SubtitleDocumentStore {

  private final Path root;

  public SubtitleDocumentStore(
      @NonNull SubtitleProperties properties, @NonNull ServerSettingsRepository serverSettings) {
    this.root = Path.of(properties.storagePath()).resolve(serverSettings.databaseId().toString());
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
   * entry whose name is not an id, a folder that a delete removes, and an entry it cannot read,
   * whose failure goes to {@code failures}.
   */
  public List<StoredAttemptFolder> attemptFolders(Consumer<Exception> failures) {
    return idFolders(root, failures).stream()
        .flatMap(
            mediaFileFolder ->
                idFolders(mediaFileFolder.path(), failures).stream()
                    .map(
                        attemptFolder ->
                            new StoredAttemptFolder(
                                new SubtitleAttemptFolder(mediaFileFolder.id(), attemptFolder.id()),
                                attemptFolder.lastModified())))
        .toList();
  }

  /**
   * Deletes each media file folder that holds nothing and whose last write is before the cutoff. A
   * folder that it cannot read or delete stays, and the failure goes to {@code failures}.
   */
  public void deleteEmptyMediaFileFoldersWrittenBefore(
      Instant cutoff, Consumer<Exception> failures) {
    idFolders(root, failures).stream()
        .filter(folder -> folder.lastModified().isBefore(cutoff))
        .forEach(folder -> deleteIfEmpty(folder.path(), failures));
  }

  private static List<IdFolder> idFolders(Path parent, Consumer<Exception> failures) {
    try (var entries = Files.list(parent)) {
      return entries.flatMap(entry -> idFolder(entry, failures).stream()).toList();
    } catch (NoSuchFileException _) {
      return List.of();
    } catch (IOException | UncheckedIOException e) {
      failures.accept(e);
      return List.of();
    }
  }

  private static Optional<IdFolder> idFolder(Path entry, Consumer<Exception> failures) {
    var name = entry.getFileName().toString();
    if (!isId(name)) {
      return Optional.empty();
    }

    return attributesOf(entry, failures)
        .filter(BasicFileAttributes::isDirectory)
        .map(
            attributes ->
                new IdFolder(
                    entry, UUID.fromString(name), attributes.lastModifiedTime().toInstant()));
  }

  private static boolean isId(String name) {
    try {
      return UUID.fromString(name).toString().equals(name);
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  private static Optional<BasicFileAttributes> attributesOf(
      Path entry, Consumer<Exception> failures) {
    try {
      return Optional.of(
          Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      failures.accept(e);
      return Optional.empty();
    }
  }

  private static void deleteIfEmpty(Path mediaFileFolder, Consumer<Exception> failures) {
    try {
      Files.deleteIfExists(mediaFileFolder);
    } catch (DirectoryNotEmptyException _) {
      // The media file folder still holds an attempt folder or another entry.
    } catch (IOException e) {
      failures.accept(e);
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

  private record IdFolder(Path path, UUID id, Instant lastModified) {}
}
