package com.streamarr.server.services.subtitle;

import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.audit.SystemWork;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The periodic sweep of subtitle attempt folders (ADR 0112). It deletes an attempt folder only when
 * the sweep before it found that folder deletable too, so a stream session that registers between
 * the two sweeps keeps it. An old empty media file folder goes at the first sweep that finds it.
 */
@Slf4j
@Component
@Builder
public class SubtitleAttemptFolderSweeper {

  // An attempt ends by its timeout at the latest; the margin covers its stop and its publication.
  private static final Duration MARGIN = Duration.ofHours(1);

  @NonNull private final SubtitleDocumentStore store;
  @NonNull private final SubtitleExtractionRepository repository;
  @NonNull private final SubtitleAttemptFoldersInUse foldersInUse;
  @NonNull private final SubtitleExtractionProperties extraction;
  @NonNull private final Clock clock;
  @NonNull private final SubtitleSweepFailureMetrics failureMetrics;

  private final AtomicReference<Set<SubtitleAttemptFolder>> deletableAtLastSweep =
      new AtomicReference<>(Set.of());
  private final AtomicBoolean sweeping = new AtomicBoolean();

  // A fixed rate runs each firing on its own thread, so a stalled sweep never holds the scheduler's
  // thread. A short initial delay: an instance restarted more often would never sweep.
  @Scheduled(initialDelayString = "PT5M", fixedRateString = "${subtitle.sweep-interval}")
  public void sweep() {
    // A firing that comes while a sweep still runs is skipped and does not count as a sweep.
    if (!sweeping.compareAndSet(false, true)) {
      return;
    }

    try {
      SystemWork.runAsSystemActor(this::deleteUnusedFolders);
    } catch (RuntimeException e) {
      // A failed sweep deletes nothing and keeps the folders that the last sweep found deletable.
      failureMetrics.countFailedSweep();
      log.warn("The subtitle attempt folder sweep failed; the next firing sweeps again", e);
    } finally {
      sweeping.set(false);
    }
  }

  private void deleteUnusedFolders() {
    var cutoff = clock.instant().minus(extraction.timeout()).minus(MARGIN);
    var stored = store.storedFolders(this::leaveFolder);
    var deletable = deletableFolders(stored.attemptFolders(), cutoff);
    var deletableBefore = deletableAtLastSweep.getAndSet(deletable);
    deletable.stream().filter(deletableBefore::contains).forEach(this::deleteAttempt);
    stored.emptyMediaFileFolders().stream()
        .filter(folder -> folder.lastModified().isBefore(cutoff))
        .forEach(
            folder -> store.deleteEmptyMediaFileFolder(folder.mediaFileId(), this::leaveFolder));
  }

  private void deleteAttempt(SubtitleAttemptFolder folder) {
    try {
      store.deleteAttempt(folder);
    } catch (UncheckedIOException e) {
      leaveFolder(e);
    }
  }

  // The folder stays, and the sweep goes on with the others.
  private void leaveFolder(Exception failure) {
    failureMetrics.countLeftFolder();
    log.warn("The subtitle attempt folder sweep left a folder that it could not handle", failure);
  }

  private Set<SubtitleAttemptFolder> deletableFolders(
      List<StoredAttemptFolder> attemptFolders, Instant cutoff) {
    var accepted = repository.acceptedAttemptIds();
    var inUse = foldersInUse.attemptFoldersInUse();
    return attemptFolders.stream()
        .filter(stored -> stored.lastModified().isBefore(cutoff))
        .map(StoredAttemptFolder::folder)
        .filter(folder -> !folder.attemptId().equals(accepted.get(folder.mediaFileId())))
        .filter(folder -> !inUse.contains(folder))
        .collect(Collectors.toUnmodifiableSet());
  }
}
