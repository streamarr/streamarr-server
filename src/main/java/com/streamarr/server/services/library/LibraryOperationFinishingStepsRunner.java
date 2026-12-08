package com.streamarr.server.services.library;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.exceptions.LibraryNotFoundException;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs the steps the operation's kind and conclusion select before the transaction that ends it. A
 * step reads the disk outside any transaction, then writes in its own, which shares the operation's
 * row, so a step for an ended operation does nothing and a rerun has the same effect.
 */
@Slf4j
@Service
@Builder
@RequiredArgsConstructor
public class LibraryOperationFinishingStepsRunner {

  private final LibraryOperationRepository libraryOperations;
  private final LibraryRepository libraryRepository;
  private final LibraryFolderCheck libraryFolderCheck;
  private final OrphanedMediaFileCleanupService orphanedMediaFileCleanupService;
  private final PlatformTransactionManager transactionManager;

  /**
   * A failed step leaves the library as it was, and the operation still ends. Returns {@code
   * FAILED} when a finished scan's folder check fails; otherwise the given conclusion.
   */
  public LibraryOperationConclusion runFinishingSteps(
      LibraryOperation operation, LibraryOperationConclusion conclusion) {
    if (!removesMissingMediaFiles(operation, conclusion)) {
      return conclusion;
    }

    Optional<Library> library;
    try {
      library = findScannableLibraryOfUnendedOperation(operation);
    } catch (RuntimeException e) {
      logLibraryFolderNotFoundScannable(operation, e);
      return LibraryOperationConclusion.FAILED;
    }

    if (library.isEmpty()) {
      return conclusion;
    }

    List<UUID> missingMediaFileIds;
    try {
      missingMediaFileIds = orphanedMediaFileCleanupService.findMissingMediaFileIds(library.get());
    } catch (RuntimeException e) {
      logRemovalFailed(operation, e);
      return conclusion;
    }

    return removeMissingMediaFiles(operation, conclusion, missingMediaFileIds);
  }

  private static boolean removesMissingMediaFiles(
      LibraryOperation operation, LibraryOperationConclusion conclusion) {
    return switch (operation.kind()) {
      case SCAN -> conclusion == LibraryOperationConclusion.FINISHED;
      case REFRESH -> false;
    };
  }

  // Empty when the operation has ended or a stop is stored, so the step does nothing.
  private Optional<Library> findScannableLibraryOfUnendedOperation(LibraryOperation operation) {
    if (libraryOperations.findLibraryOperation(operation.id()).isEmpty()
        || libraryOperations.hasStoredStop(operation.id())) {
      return Optional.empty();
    }

    var library = findLibrary(operation);
    libraryFolderCheck.requireScannableFolder(library);
    return Optional.of(library);
  }

  private LibraryOperationConclusion removeMissingMediaFiles(
      LibraryOperation operation,
      LibraryOperationConclusion conclusion,
      List<UUID> missingMediaFileIds) {
    var libraryFolderScannable = new AtomicBoolean();
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              _ ->
                  removeMissingMediaFilesOfScannableLibrary(
                      operation, missingMediaFileIds, libraryFolderScannable));
    } catch (RuntimeException e) {
      // Only a removal that fails after the library folder was found scannable keeps the scan's
      // conclusion. Any earlier failure, including a check that cannot finish or a rollback that
      // replaces the check's exception, leaves the folder unchecked and fails the scan.
      if (libraryFolderScannable.get()) {
        logRemovalFailed(operation, e);
        return conclusion;
      }

      logLibraryFolderNotFoundScannable(operation, e);
      return LibraryOperationConclusion.FAILED;
    }

    return conclusion;
  }

  private void removeMissingMediaFilesOfScannableLibrary(
      LibraryOperation operation,
      List<UUID> missingMediaFileIds,
      AtomicBoolean libraryFolderScannable) {
    // A stop stored after the execution last read it skips this step, which has not started. A
    // stop stored once the step started lets the step finish.
    if (!libraryOperations.tryLockLibraryOperation(operation.id())
        || libraryOperations.hasStoredStop(operation.id())) {
      return;
    }

    // The shared row of the operation keeps its library from being deleted.
    var library = findLibrary(operation);
    // A share can unmount while the scan waits for artwork, the disk sweep runs, or this step
    // waits for the operation's row, and an unmounted share looks like a library whose every
    // media file is missing.
    libraryFolderCheck.requireScannableFolder(library);
    libraryFolderScannable.set(true);
    orphanedMediaFileCleanupService.removeMissingMediaFiles(library, missingMediaFileIds);
  }

  private Library findLibrary(LibraryOperation operation) {
    return libraryRepository
        .findById(operation.libraryId())
        .orElseThrow(() -> new LibraryNotFoundException(operation.libraryId()));
  }

  private static void logRemovalFailed(LibraryOperation operation, RuntimeException e) {
    log.error(
        "Failed to remove missing media files at the end of the scan of library {}.",
        operation.libraryId(),
        e);
  }

  private static void logLibraryFolderNotFoundScannable(
      LibraryOperation operation, RuntimeException e) {
    log.error(
        "Removed no missing media files at the end of the scan of library {}, because its"
            + " library folder was not found scannable.",
        operation.libraryId(),
        e);
  }
}
