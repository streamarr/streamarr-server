package com.streamarr.server.services.library;

import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.SkippedFile;
import com.streamarr.server.domain.SkippedFileReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.exceptions.LibraryScanFailedException;
import com.streamarr.server.repositories.SkippedFileRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.artwork.ArtworkRunWaiter;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.concurrency.AdmittedTaskReport;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.filepath.FilepathSoftLinks;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.springframework.stereotype.Service;

/**
 * Walks a library's files during a scan and matches each media file, and matches a single file that
 * the library watcher reported.
 */
@Slf4j
@Service
public class LibraryFileWalk {

  private final Clock clock;
  private final IgnoredFileValidator ignoredFileValidator;
  private final VideoExtensionValidator videoExtensionValidator;
  private final MovieFileProcessor movieFileProcessor;
  private final SeriesFileProcessor seriesFileProcessor;
  private final MediaFileRepository mediaFileRepository;
  private final FileSystem fileSystem;
  private final FileDiscoveryRuns fileDiscoveryRuns;
  private final LibraryOperationAdmissions libraryOperationAdmissions;
  private final ArtworkRunWaiter artworkRunWaiter;
  private final SkippedFileRepository skippedFileRepository;

  @Builder
  public LibraryFileWalk(
      Clock clock,
      IgnoredFileValidator ignoredFileValidator,
      VideoExtensionValidator videoExtensionValidator,
      MovieFileProcessor movieFileProcessor,
      SeriesFileProcessor seriesFileProcessor,
      MediaFileRepository mediaFileRepository,
      FileSystem fileSystem,
      FileDiscoveryRuns fileDiscoveryRuns,
      LibraryOperationAdmissions libraryOperationAdmissions,
      ArtworkRunWaiter artworkRunWaiter,
      SkippedFileRepository skippedFileRepository) {
    this.clock = clock;
    this.ignoredFileValidator = ignoredFileValidator;
    this.videoExtensionValidator = videoExtensionValidator;
    this.movieFileProcessor = movieFileProcessor;
    this.seriesFileProcessor = seriesFileProcessor;
    this.mediaFileRepository = mediaFileRepository;
    this.fileSystem = fileSystem;
    this.fileDiscoveryRuns = fileDiscoveryRuns;
    this.libraryOperationAdmissions = libraryOperationAdmissions;
    this.artworkRunWaiter = artworkRunWaiter;
    this.skippedFileRepository = skippedFileRepository;
  }

  /**
   * Walks the library without following soft links (ADR 0101), saving skipped entries while the
   * operation exists, and admits each file's task through the adaptive limit (ADR 0041). A failed
   * walk or task throws {@link LibraryScanFailedException}.
   */
  public FileDiscovery discoverFiles(
      Library library, UUID libraryOperationId, AdmissionEnd admissionEnd)
      throws InterruptedException {
    skippedFileRepository.deleteSkippedFilesOfOtherLibraryOperations(
        library.getId(), libraryOperationId);
    var discovery = fileDiscoveryRuns.openScan(library, libraryOperationId);
    var walk = new ScanWalk(library, libraryOperationId, admissionEnd);
    try (discovery;
        var admission = libraryOperationAdmissions.openScanAdmission(library);
        var stream = Files.walk(FilepathCodec.decode(fileSystem, library.getFilepathUri()))) {

      var files =
          stream
              .map(this::walkEntry)
              .takeWhile(walk::admits)
              .flatMap(entry -> walk.regularFile(entry).stream())
              .iterator();
      var listings =
          library.getType() == MediaType.SERIES
              ? seriesFileProcessor.legacyListings(library)
              : discovery.listings();
      var failures =
          admission.forkAdmittedTasks(
              walk.untilReached(files),
              listed -> processAdmittedFile(discovery, listed, listings),
              SystemWork.newThreadFactoryRunningAsSystemActor("library-scan-file-"));
      throwIfAnyFileFailed(library, failures);

    } catch (IOException | UncheckedIOException | SecurityException | InvalidPathException e) {
      throw new LibraryScanFailedException(library.getName(), e);
    }

    return discovery;
  }

  /**
   * Matches a file the library watcher reported, and waits for nothing. Soft links, unreadable or
   * unsupported paths, other libraries' files and matched files are left as they are.
   */
  public void processDiscoveredFile(Library library, Path path) {
    if (isSkippedByScans(library, path) || !keepSupportedOrWarn(path)) {
      return;
    }

    try (var discovery = fileDiscoveryRuns.open("file discovery in", library)) {
      processFile(discovery, path, Optional.empty());
    }
  }

  // A scan never walks through a soft link and skips an entry it cannot read, so the watcher skips
  // the same files: the file itself and every folder from the library folder down to it must be
  // readable and must not be soft links.
  private boolean isSkippedByScans(Library library, Path path) {
    var libraryFolder = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    try {
      return FilepathSoftLinks.hasSoftLinkFrom(libraryFolder, path);
    } catch (IOException _) {
      return true;
    }
  }

  // Reads the entry itself, never a soft link's target. Files.walk already read these attributes,
  // so this fails only when the entry changed since; an entry that has gone leaves nothing to skip.
  private WalkEntry walkEntry(Path path) {
    BasicFileAttributes attributes;
    try {
      attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException _) {
      return new WalkEntry.Other();
    } catch (IOException _) {
      return new WalkEntry.Skipped(path, SkippedFileReason.UNREADABLE);
    }

    if (attributes.isSymbolicLink()) {
      return new WalkEntry.Skipped(path, SkippedFileReason.SOFT_LINK);
    }

    if (!attributes.isRegularFile() || ignoredFileValidator.shouldIgnore(path)) {
      return new WalkEntry.Other();
    }

    if (!hasSupportedExtension(path)) {
      return new WalkEntry.Skipped(path, SkippedFileReason.UNSUPPORTED_FILE_TYPE);
    }

    return new WalkEntry.RegularFile(new ListedFile(path, SourceFileSnapshot.of(attributes)));
  }

  // One scan's walk. Its end is the execution's admission end, or the end of the scan's library
  // operation: a skipped file that cannot be saved because the operation no longer exists means
  // that another execution of the operation ended it, so this walk admits nothing further.
  private final class ScanWalk implements AdmissionEnd {

    private final Library library;
    private final UUID libraryOperationId;
    private final AdmissionEnd admissionEnd;
    private volatile boolean libraryOperationEnded;

    private ScanWalk(Library library, UUID libraryOperationId, AdmissionEnd admissionEnd) {
      this.library = library;
      this.libraryOperationId = libraryOperationId;
      this.admissionEnd = admissionEnd;
    }

    @Override
    public boolean isReached() {
      return libraryOperationEnded || admissionEnd.isReached();
    }

    // The walk ends at the entry after a save that finds the operation ended, and at a skipped
    // entry once the admission end is reached, so a stop never waits for the remaining skipped
    // entries to be saved.
    private boolean admits(WalkEntry entry) {
      if (libraryOperationEnded) {
        return false;
      }

      return !(entry instanceof WalkEntry.Skipped) || !admissionEnd.isReached();
    }

    // Saves a skipped entry as a skipped file of the scan and lists only the files to match.
    private Optional<ListedFile> regularFile(WalkEntry entry) {
      return switch (entry) {
        case WalkEntry.RegularFile(var listed) -> Optional.of(listed);
        case WalkEntry.Skipped(var path, var reason) -> {
          var saved =
              skippedFileRepository.trySave(
                  SkippedFile.builder()
                      .libraryId(library.getId())
                      .libraryOperationId(libraryOperationId)
                      .filepathUri(FilepathCodec.encodeEntry(path))
                      .reason(reason)
                      .build());
          if (!saved) {
            libraryOperationEnded = true;
          }

          yield Optional.empty();
        }
        case WalkEntry.Other _ -> Optional.empty();
      };
    }
  }

  private sealed interface WalkEntry {

    record RegularFile(ListedFile listed) implements WalkEntry {}

    record Skipped(Path path, SkippedFileReason reason) implements WalkEntry {}

    record Other() implements WalkEntry {}
  }

  // The task keeps its admission until the primary artwork it requested has recorded results, so
  // its latency includes that artwork.
  private AdmittedTaskReport processAdmittedFile(
      FileDiscovery discovery, ListedFile listed, SeasonListings listings)
      throws InterruptedException {
    var taskDiscovery =
        discovery.toBuilder()
            .artworkRun(discovery.artworkRun().openTaskRun())
            .listings(listings)
            .build();
    MatchingOutcome outcome;
    try (taskDiscovery) {
      outcome = processListedFile(taskDiscovery, listed);
    }

    if (!artworkRunWaiter.tryAwaitTaskResults(taskDiscovery.artworkRun())) {
      return AdmittedTaskReport.DROP;
    }

    return AdmissionReports.forMatching(outcome);
  }

  // The probe is requested with the snapshot the listing observed, so a source that becomes
  // unreadable afterwards fails its probe attempt rather than the scan.
  private MatchingOutcome processListedFile(FileDiscovery discovery, ListedFile listed) {
    return processFile(discovery, listed.path(), Optional.of(listed.snapshot()));
  }

  private record ListedFile(Path path, SourceFileSnapshot snapshot) {}

  private static void throwIfAnyFileFailed(Library library, List<Throwable> failures) {
    if (failures.isEmpty()) {
      return;
    }

    var scanFailure =
        new LibraryScanFailedException(library.getName(), failures.size(), failures.getFirst());
    failures.stream().skip(1).forEach(scanFailure::addSuppressed);
    throw scanFailure;
  }

  private MatchingOutcome processFile(
      FileDiscovery discovery, Path path, Optional<SourceFileSnapshot> listed) {
    var library = discovery.library();
    var libraryMediaFile = findOrCreateLibraryMediaFile(library, path);

    if (libraryMediaFile.isEmpty()) {
      return new MatchingOutcome.SkippedAsAnotherLibrarysFile();
    }

    var mediaFile = libraryMediaFile.get();
    var found = clock.instant();
    if (!isAlreadyMatched(mediaFile)) {
      mediaFile.setDiscoveredAt(found);
      mediaFile.setModifiedAt(
          library.getFirstScanPeriod() == FirstScanPeriod.CLOSED
              ? null
              : initialArrival(path, listed, found));
    }

    listed.ifPresentOrElse(
        snapshot -> discovery.probeRun().request(mediaFile.getId(), snapshot),
        () -> discovery.probeRun().request(mediaFile.getId()));

    if (mediaFile.getStatus() == MediaFileStatus.EPISODE_NOT_LISTED) {
      return new MatchingOutcome.SkippedAsUnlisted();
    }

    if (isAlreadyMatched(mediaFile)) {
      return discovery
          .listings()
          .legacySeason(mediaFile.getMediaId())
          .map(season -> seriesFileProcessor.checkLegacySeason(discovery, season))
          .orElseGet(MatchingOutcome.SkippedAsMatched::new);
    }

    return switch (library.getType()) {
      case MOVIE -> movieFileProcessor.process(discovery, mediaFile);
      case SERIES -> seriesFileProcessor.process(discovery, mediaFile);
      default -> throw new IllegalStateException("Unsupported media type: " + library.getType());
    };
  }

  // Files with other extensions are not media files, so they get no task and no media_file row.
  private boolean keepSupportedOrWarn(Path path) {
    if (hasSupportedExtension(path)) {
      return true;
    }

    log.warn(
        "Unsupported file extension: {} for filepath {}.",
        getExtension(path),
        path.toAbsolutePath());
    return false;
  }

  private boolean hasSupportedExtension(Path path) {
    return videoExtensionValidator.validate(getExtension(path));
  }

  private String getExtension(Path path) {
    return FilenameUtils.getExtension(path.getFileName().toString());
  }

  // A file joins only an item of its own library. Removing a library deletes its items, and every
  // file attached to them, so this library must neither match nor change a file another library
  // holds. The result is empty for such a file.
  private Optional<MediaFile> findOrCreateLibraryMediaFile(Library library, Path path) {
    var absoluteFilepath = FilepathCodec.encode(path);
    var mediaFile =
        mediaFileRepository
            .findFirstByFilepathUri(absoluteFilepath)
            .orElseGet(() -> storeNewMediaFile(library, path, absoluteFilepath));

    if (!library.getId().equals(mediaFile.getLibraryId())) {
      return Optional.empty();
    }

    var filename = FilepathCodec.filenameOf(absoluteFilepath);
    if (!filename.equals(mediaFile.getFilename())) {
      mediaFileRepository.updateFilename(mediaFile.getId(), filename);
      mediaFile.setFilename(filename);
    }

    return Optional.of(mediaFile);
  }

  // Another server instance can store the same path first. Every writer then uses the stored file.
  private MediaFile storeNewMediaFile(Library library, Path path, String absoluteFilepath) {
    long fileSize = 0;

    try {
      fileSize = Files.size(path);
    } catch (IOException | SecurityException ex) {
      log.error("Could not get filesize at path: {} media might be corrupt.", absoluteFilepath, ex);
    }

    mediaFileRepository.insertIfAbsent(
        MediaFile.builder()
            .status(MediaFileStatus.UNMATCHED)
            .filename(FilepathCodec.filenameOf(absoluteFilepath))
            .filepathUri(absoluteFilepath)
            .size(fileSize)
            .libraryId(library.getId())
            .build());
    return mediaFileRepository.findFirstByFilepathUri(absoluteFilepath).orElseThrow();
  }

  private boolean isAlreadyMatched(MediaFile file) {
    return file.getStatus() == MediaFileStatus.MATCHED;
  }

  private static Instant initialArrival(
      Path path, Optional<SourceFileSnapshot> listed, Instant found) {
    try {
      var modified =
          listed.isPresent()
              ? listed.get().modifiedAt()
              : Optional.ofNullable(Files.getLastModifiedTime(path))
                  .map(FileTime::toInstant)
                  .orElse(found);
      return modified.isAfter(Instant.EPOCH) && modified.isBefore(found) ? modified : found;
    } catch (IOException | SecurityException _) {
      return found;
    }
  }
}
