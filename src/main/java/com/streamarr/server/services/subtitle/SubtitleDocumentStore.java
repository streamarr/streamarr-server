package com.streamarr.server.services.subtitle;

import com.google.common.io.MoreFiles;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.repositories.ServerSettingsRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Arrays;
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
   * Opens the attempt's file for reads at any position, or answers empty when the attempt's folder
   * holds no such file. The caller closes the channel.
   */
  public Optional<FileChannel> openFile(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    try {
      return Optional.of(FileChannel.open(pathOf(folder, file), StandardOpenOption.READ));
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to open " + file + " of " + folder, e);
    }
  }

  /**
   * Whether the attempt's folder holds each document of every extracted track and every delivered
   * font as a regular file; a failed extraction needs none. Throws {@link UncheckedIOException}
   * when it cannot read whether a file is there, rather than count the file missing.
   */
  public boolean holdsEveryFile(SubtitleExtraction extraction) {
    return switch (extraction.outcome()) {
      case SubtitleExtractionOutcome.Failed _ -> true;
      case SubtitleExtractionOutcome.Extracted(var tracks, var fonts) -> {
        var folder = new SubtitleAttemptFolder(extraction.mediaFileId(), extraction.attemptId());
        yield requiredFiles(tracks, fonts).allMatch(file -> holdsRegularFile(folder, file));
      }
    };
  }

  // Follows a link, as Files.isRegularFile does: a link to nothing is a missing file.
  private boolean holdsRegularFile(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    try {
      return Files.readAttributes(pathOf(folder, file), BasicFileAttributes.class).isRegularFile();
    } catch (NoSuchFileException _) {
      return false;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to check " + file + " of " + folder, e);
    }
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
      if (!foundOnlyMissingFiles(e)) {
        throw new UncheckedIOException("Failed to delete the attempt folder: " + folder, e);
      }
    }
  }

  // MoreFiles reports a file or folder that another delete removed first, such as another server
  // instance's sweep, as a suppressed NoSuchFileException of a failure to delete the folder.
  private static boolean foundOnlyMissingFiles(IOException failure) {
    var suppressed = failure.getSuppressed();
    return suppressed.length > 0
        && Arrays.stream(suppressed).allMatch(NoSuchFileException.class::isInstance);
  }

  /**
   * Lists each folder once, without following a symbolic link: every attempt folder, and each media
   * file folder that holds nothing. Skips a name that is not an id and a folder that a delete
   * removes; an entry that it cannot read is skipped too, and its failure goes to {@code failures}.
   */
  public StoredFolders storedFolders(Consumer<Exception> failures) {
    var mediaFileFolders =
        databaseFolderEntries(failures)
            .map(entries -> idFolders(entries, failures))
            .orElse(List.of());
    var listed =
        mediaFileFolders.stream()
            .flatMap(
                folder ->
                    entriesOf(folder.path(), failures)
                        .map(entries -> new ListedFolder(folder, entries))
                        .stream())
            .toList();
    var attemptFolders =
        listed.stream()
            .flatMap(
                mediaFileFolder ->
                    idFolders(mediaFileFolder.entries(), failures).stream()
                        .map(attemptFolder -> storedAttemptFolder(mediaFileFolder, attemptFolder)))
            .toList();
    var emptyMediaFileFolders =
        listed.stream()
            .filter(mediaFileFolder -> mediaFileFolder.entries().isEmpty())
            .map(
                mediaFileFolder ->
                    new StoredMediaFileFolder(
                        mediaFileFolder.folder().id(), mediaFileFolder.folder().lastModified()))
            .toList();
    return new StoredFolders(attemptFolders, emptyMediaFileFolders);
  }

  /**
   * Deletes the media file folder unless it holds an entry by now. A folder that it cannot delete
   * stays, and the failure goes to {@code failures}.
   */
  public void deleteEmptyMediaFileFolder(UUID mediaFileId, Consumer<Exception> failures) {
    try {
      Files.deleteIfExists(root.resolve(mediaFileId.toString()));
    } catch (DirectoryNotEmptyException _) {
      // An attempt wrote into the folder after the listing.
    } catch (IOException e) {
      failures.accept(e);
    }
  }

  // A link here could lead to another database's folders, so it is refused, and goes to failures.
  private Optional<List<Path>> databaseFolderEntries(Consumer<Exception> failures) {
    if (Files.isSymbolicLink(root)) {
      failures.accept(
          new FileSystemException(root.toString(), null, "The database folder is a symbolic link"));
      return Optional.empty();
    }

    return entriesOf(root, failures);
  }

  // Empty when the folder does not exist or cannot be listed; the latter goes to failures.
  private static Optional<List<Path>> entriesOf(Path folder, Consumer<Exception> failures) {
    try (var entries = Files.list(folder)) {
      return Optional.of(entries.toList());
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException | UncheckedIOException e) {
      failures.accept(e);
      return Optional.empty();
    }
  }

  private static List<IdFolder> idFolders(List<Path> entries, Consumer<Exception> failures) {
    return entries.stream().flatMap(entry -> idFolder(entry, failures).stream()).toList();
  }

  private static StoredAttemptFolder storedAttemptFolder(
      ListedFolder mediaFileFolder, IdFolder attemptFolder) {
    return new StoredAttemptFolder(
        new SubtitleAttemptFolder(mediaFileFolder.folder().id(), attemptFolder.id()),
        attemptFolder.lastModified());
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
      case PGS -> ".sup";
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
    // A PGS track keeps its SUP document alone, never a WebVTT rendition.
    if (result.track().source() instanceof SubtitleTrackSource.InFilePgsStream) {
      return extracted.originalDocument().stream()
          .map(format -> new SubtitleAttemptFile.OriginalDocument(trackNumber, format));
    }

    return Stream.<SubtitleAttemptFile>concat(
        Stream.of(new SubtitleAttemptFile.WebVttDocument(trackNumber)),
        extracted.originalDocument().stream()
            .map(format -> new SubtitleAttemptFile.OriginalDocument(trackNumber, format)));
  }

  private record IdFolder(Path path, UUID id, Instant lastModified) {}

  private record ListedFolder(IdFolder folder, List<Path> entries) {}
}
