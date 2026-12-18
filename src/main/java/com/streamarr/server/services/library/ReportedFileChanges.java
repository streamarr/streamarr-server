package com.streamarr.server.services.library;

import com.streamarr.librarywatcher.v1.FileChange;
import com.streamarr.server.domain.subtitle.SubtitleFileName;
import com.streamarr.server.exceptions.ProbeTaskSchedulingException;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.WorkOutcome;
import com.streamarr.server.services.subtitle.SubtitleExtractionQueue;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.stereotype.Component;

/**
 * Applies each file change that the library watcher reports through JetStream, as the server did
 * when it watched the library folders itself (ADR 0121).
 */
@Slf4j
@Component
@ConditionalOnNats
public class ReportedFileChanges {

  private final LibraryRepository libraries;
  private final LibraryManagementService libraryManagementService;
  private final IgnoredFileValidator ignoredFileValidator;
  private final SubtitleExtractionQueue subtitleExtractionQueue;

  @Builder
  ReportedFileChanges(
      @NonNull NatsMessaging nats,
      @NonNull LibraryRepository libraries,
      @NonNull LibraryManagementService libraryManagementService,
      @NonNull IgnoredFileValidator ignoredFileValidator,
      @NonNull SubtitleExtractionQueue subtitleExtractionQueue) {
    this.libraries = libraries;
    this.libraryManagementService = libraryManagementService;
    this.ignoredFileValidator = ignoredFileValidator;
    this.subtitleExtractionQueue = subtitleExtractionQueue;
    nats.consume(NatsSubject.LIBRARY_FILES, this::receive);
  }

  private record ReportedChange(UUID libraryId, Path path, boolean deleted) {}

  private WorkOutcome receive(List<String> subjectTokens, FileChange change) {
    var report = reportedChange(subjectTokens, change);
    if (report.isEmpty()) {
      return WorkOutcome.REJECTED;
    }

    try {
      return apply(report.get());
    } catch (RuntimeException failure) {
      return outcomeOf(report.get().path(), failure);
    }
  }

  // The subject is streamarr.library.files.<libraryId>.<pathHash>; the server needs no hash.
  private static Optional<ReportedChange> reportedChange(
      List<String> subjectTokens, FileChange change) {
    try {
      if (subjectTokens.size() != 2) {
        throw new IllegalArgumentException("The subject names no library and path hash.");
      }

      var libraryId = UUID.fromString(subjectTokens.getFirst());
      var path = FilepathCodec.decodePathBytes(change.getPath().toByteArray()).normalize();
      return switch (change.getKind()) {
        case FILE_CHANGE_KIND_CHANGED -> Optional.of(new ReportedChange(libraryId, path, false));
        case FILE_CHANGE_KIND_DELETED -> Optional.of(new ReportedChange(libraryId, path, true));
        case FILE_CHANGE_KIND_UNSPECIFIED, UNRECOGNIZED ->
            throw new IllegalArgumentException("The change names no known kind.");
      };
    } catch (IllegalArgumentException e) {
      log.warn("Rejected a file change of the library watcher that names no change.", e);
      return Optional.empty();
    }
  }

  private WorkOutcome apply(ReportedChange report) {
    if (!isInItsLibrary(report)) {
      log.warn("Rejected a reported change to {}, which its library does not hold.", report.path());
      return WorkOutcome.REJECTED;
    }

    if (report.deleted()) {
      deleted(report.path());
      return WorkOutcome.DONE;
    }

    changed(report.libraryId(), report.path());
    return WorkOutcome.DONE;
  }

  // Path.startsWith compares whole names; the reported path is normalized, so it holds no "..".
  private boolean isInItsLibrary(ReportedChange report) {
    return libraries
        .findById(report.libraryId())
        .map(library -> FilepathCodec.decode(library.getFilepathUri()).normalize())
        .filter(folder -> report.path().startsWith(folder) && !report.path().equals(folder))
        .isPresent();
  }

  private void deleted(Path path) {
    if (isSubtitleFile(path)) {
      requestSubtitleExtractions(path);
    }
  }

  private void changed(UUID libraryId, Path path) {
    if (Files.isDirectory(path)) {
      return;
    }

    if (isSubtitleFile(path)) {
      requestSubtitleExtractions(path);
      return;
    }

    if (!ignoredFileValidator.shouldIgnore(path)) {
      libraryManagementService.processDiscoveredFile(libraryId, path);
    }
  }

  private static boolean isSubtitleFile(Path path) {
    var name = path.getFileName();
    return name != null && SubtitleFileName.isSubtitleFileName(name.toString());
  }

  private void requestSubtitleExtractions(Path subtitleFile) {
    SystemWork.runAsSystemActor(
        () -> subtitleExtractionQueue.requestExtractionsBeside(FilepathCodec.encode(subtitleFile)));
  }

  // A database or probe queue failure can pass, so JetStream delivers the change again.
  private static WorkOutcome outcomeOf(Path path, RuntimeException failure) {
    if (failure instanceof ProbeTaskSchedulingException
        || ExceptionUtils.indexOfType(failure, SQLException.class) >= 0) {
      log.warn("Could not apply the reported change to {} yet.", path, failure);
      return WorkOutcome.RETRY;
    }

    log.error("Could not apply the reported change to {}.", path, failure);
    return WorkOutcome.REJECTED;
  }
}
