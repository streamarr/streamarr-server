package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.ProbedMediaFile;
import com.streamarr.server.domain.subtitle.SubtitleFileName;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.ProbedMediaFileRepository;
import com.streamarr.server.repositories.media.SubtitleExtractionPriorityRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.events.subtitle.PlayableMediaFileRequestedEvent;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.events.subtitle.SubtitleFileChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.FileSystem;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Requests subtitle extractions after a probe publication or an execution's removal commits or a
 * subtitle file changes, for every probed file at startup, and ahead of the rest for a played file.
 * Each request runs outside transactions, on its caller's thread or its own, and counts its result.
 */
@Slf4j
@Component
@Builder
@RequiredArgsConstructor
public class SubtitleExtractionQueue implements AutoCloseable {

  static final String REQUESTS_METRIC = "streamarr.subtitles.extraction_requests";
  static final int PAGE_SIZE = 100;
  private static final String CANCELLED = "cancelled";
  private static final String REQUESTED = "requested";
  private static final String NOT_NEEDED = "not_needed";
  private static final String FAILED = "failed";
  private static final String PROBE_TRIGGER = "probe";
  private static final String BACKFILL_TRIGGER = "backfill";
  private static final String PLAYBACK_TRIGGER = "playback";
  private static final String WATCHER_TRIGGER = "watcher";
  private static final String COMPLETION_TRIGGER = "completion";
  // PostgreSQL orders every other UUID after this one.
  private static final UUID BEFORE_EVERY_ID = new UUID(0, 0);
  // A cancelled run ends within milliseconds and then counts its outcome. Without this wait the
  // meter registry, which closes after the queue, could close before the count.
  private static final Duration CLOSE_BOUND = Duration.ofSeconds(1);

  private final SubtitleExtractionRequester requester;
  private final ProbedMediaFileRepository probedFiles;
  private final MediaFileRepository mediaFiles;
  private final SubtitleExtractionPriorityRepository priorities;
  private final SubtitleExtractionProperties properties;
  private final MeterRegistry meterRegistry;
  private final FileSystem fileSystem;
  private final ExecutorService work =
      SystemWork.newExecutorRunningAsSystemActor("subtitle-extraction-queue-");

  /**
   * Once the probe publication that stored the outcome commits, requests the file's extraction at
   * the probed priority when it is needed.
   */
  // Inline, db-scheduler's insert would run on the committed connection still bound to this
  // thread: the publisher would wait on a concurrent schedule of the file, then fail on 25P02.
  // The event's only publisher, the probe publication, runs in a transaction.
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onProbeOutcomeStored(ProbeOutcomeStoredEvent event) {
    runAside(PROBE_TRIGGER, () -> probeRequest(event.mediaFileId(), event.filepathUri()));
  }

  /**
   * Once the server is ready, requests at the backfill priority the extraction of each media file
   * whose successful stored probe outcome no stored extraction read, unless the settings turn the
   * backfill off.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void backfill() {
    if (Boolean.TRUE.equals(properties.backfillAtStartup())) {
      runAside(BACKFILL_TRIGGER, this::backfillOutcome);
    }
  }

  /**
   * Requests the played file's extraction when it is needed and moves it ahead of every other
   * extraction.
   */
  @EventListener
  public void onPlayableMediaFileRequested(PlayableMediaFileRequestedEvent event) {
    var mediaFileId = event.mediaFileId();
    runAside(PLAYBACK_TRIGGER, () -> moveAhead(mediaFileId));
  }

  /**
   * Requests at the probed priority the extraction of each media file that the subtitle file
   * belongs to, when it is needed.
   */
  @EventListener
  public void onSubtitleFileChanged(SubtitleFileChangedEvent event) {
    var filepathUri = event.filepathUri();
    runAside(WATCHER_TRIGGER, () -> subtitleFileRequest(filepathUri));
  }

  /**
   * Requests on the caller's thread, at the probed priority, the extraction of each media file that
   * the subtitle file belongs to, when it is needed. Throws when a request fails.
   */
  public void requestExtractionsBeside(String subtitleFileUri) {
    try {
      count(WATCHER_TRIGGER, requestBeside(subtitleFileUri) ? REQUESTED : NOT_NEEDED);
    } catch (RuntimeException failure) {
      count(WATCHER_TRIGGER, FAILED);
      throw failure;
    }
  }

  /**
   * Once an extraction execution's removal commits, requests the file's extraction again at the
   * probed priority when a subtitle file changed after the execution last read the folder.
   */
  // That change's request found the execution's row and scheduled nothing.
  @EventListener
  public void onSubtitleExtractionFinished(SubtitleExtractionFinishedEvent event) {
    var mediaFileId = event.mediaFileId();
    runAside(COMPLETION_TRIGGER, () -> completionRequest(mediaFileId));
  }

  private void runAside(String trigger, Supplier<String> run) {
    try {
      work.execute(() -> count(trigger, run.get()));
    } catch (RejectedExecutionException _) {
      // The server is shutting down.
      count(trigger, CANCELLED);
    }
  }

  private String probeRequest(UUID mediaFileId, String filepathUri) {
    try {
      return requester.requestIfNeeded(mediaFileId, filepathUri, SubtitleExtractionPriority.PROBED)
          ? REQUESTED
          : NOT_NEEDED;
    } catch (RuntimeException failure) {
      return failedUnlessCancelled(
          "request the subtitle extraction of media file " + mediaFileId, failure);
    }
  }

  private String completionRequest(UUID mediaFileId) {
    try {
      var mediaFile = mediaFiles.findById(mediaFileId);
      if (mediaFile.isEmpty()
          || !requester.requestIfNeeded(
              mediaFileId, mediaFile.get().getFilepathUri(), SubtitleExtractionPriority.PROBED)) {
        return NOT_NEEDED;
      }

      return REQUESTED;
    } catch (RuntimeException failure) {
      return failedUnlessCancelled(
          "request the subtitle extraction of media file " + mediaFileId, failure);
    }
  }

  private String subtitleFileRequest(String subtitleFileUri) {
    try {
      return requestBeside(subtitleFileUri) ? REQUESTED : NOT_NEEDED;
    } catch (RuntimeException failure) {
      return failedUnlessCancelled(
          "request the subtitle extractions after subtitle file " + subtitleFileUri, failure);
    }
  }

  private boolean requestBeside(String subtitleFileUri) {
    var requests =
        mediaFilesBeside(subtitleFileUri).stream()
            .map(
                mediaFile ->
                    requester.requestIfNeeded(
                        mediaFile.getId(),
                        mediaFile.getFilepathUri(),
                        SubtitleExtractionPriority.PROBED))
            .toList();
    return requests.contains(true);
  }

  // The media files beside the subtitle file whose base name the subtitle file's name carries.
  private List<MediaFile> mediaFilesBeside(String subtitleFileUri) {
    var subtitleFileName = FolderEntries.utf8NameOf(subtitleFileUri);
    if (subtitleFileName.isEmpty()) {
      return List.of();
    }

    return FolderEntries.beside(FilepathCodec.decode(fileSystem, subtitleFileUri)).stream()
        .filter(entry -> !SubtitleFileName.isSubtitleFileName(entry.name()))
        .filter(
            entry -> SubtitleFileName.belongingTo(entry.name(), subtitleFileName.get()).isPresent())
        .map(entry -> mediaFiles.findFirstByFilepathUri(entry.filepathUri()))
        .flatMap(Optional::stream)
        .toList();
  }

  // Each page starts after the last file of the page before it. A failure ends the backfill: a file
  // it did not reach gets its extraction at its next probe, when a stream session requests it, or
  // at the next startup.
  private String backfillOutcome() {
    try {
      var after = BEFORE_EVERY_ID;
      List<ProbedMediaFile> page;
      do {
        page = probedFiles.findPageAfter(after, PAGE_SIZE);
        for (var file : page) {
          if (work.isShutdown()) {
            return CANCELLED;
          }

          requester.requestIfNeeded(
              file.mediaFileId(), file.filepathUri(), SubtitleExtractionPriority.BACKFILL);
          after = file.mediaFileId();
        }
      } while (page.size() == PAGE_SIZE);

      return "completed";
    } catch (RuntimeException failure) {
      return failedUnlessCancelled("finish the subtitle extraction backfill", failure);
    }
  }

  // A scheduled extraction keeps the priority of its first request, so a needed extraction is
  // raised after its request.
  private String moveAhead(UUID mediaFileId) {
    try {
      var mediaFile = mediaFiles.findById(mediaFileId);
      if (mediaFile.isEmpty()
          || !requester.requestIfNeeded(
              mediaFileId,
              mediaFile.get().getFilepathUri(),
              SubtitleExtractionPriority.STREAM_SESSION)) {
        return NOT_NEEDED;
      }

      priorities.tryRaisePriority(mediaFileId, SubtitleExtractionPriority.STREAM_SESSION);
      return "moved";
    } catch (RuntimeException failure) {
      return failedUnlessCancelled(
          "move the subtitle extraction of media file " + mediaFileId + " ahead", failure);
    }
  }

  // A run that fails after close shut the executor down counts as cancelled, because close ends a
  // run by interrupting it.
  private String failedUnlessCancelled(String run, RuntimeException failure) {
    if (work.isShutdown()) {
      return CANCELLED;
    }

    log.warn("Could not {}", run, failure);
    return FAILED;
  }

  private void count(String trigger, String outcome) {
    meterRegistry.counter(REQUESTS_METRIC, "trigger", trigger, "outcome", outcome).increment();
  }

  /**
   * Interrupts every run already started, so a shutdown never waits for a database call, and
   * returns once they have ended or after one second. Later requests start no run.
   */
  @Override
  public void close() {
    work.shutdownNow();
    try {
      if (!work.awaitTermination(CLOSE_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
        log.warn("A subtitle extraction queue run still ran {} after its interrupt", CLOSE_BOUND);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
