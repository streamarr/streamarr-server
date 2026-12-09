package com.streamarr.server.services.library;

import com.streamarr.server.domain.task.BitrateScanPriority;
import com.streamarr.server.repositories.media.BitrateScanPriorityRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.events.library.UnmeasuredCopyStartedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Moves a file's bitrate scan ahead of the other bitrate scans when a session copies its video
 * unmeasured (ADR 0054), on its own thread, so no stream session waits for a bitrate scan.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UnmeasuredCopyListener implements AutoCloseable {

  static final String MOVED_SCANS_METRIC = "streamarr.probes.bitrate_scans_moved_forward";
  // A cancelled raise ends within milliseconds and then counts its outcome. Without this wait the
  // meter registry, which closes after the listener, could close before the count.
  private static final Duration CLOSE_BOUND = Duration.ofSeconds(1);

  private final BitrateScanPriorityRepository priorities;
  private final MeterRegistry meterRegistry;
  // The listener runs on the thread that starts the stream session. A raise can wait for the
  // scan's row lock, and waiting there would hold back the playback request.
  private final ExecutorService raises =
      SystemWork.newExecutorRunningAsSystemActor("bitrate-scan-raise-");
  // One raise per file runs at a time: a second one would wait for the same row to write the same
  // priority.
  private final Set<UUID> filesWithARunningRaise = ConcurrentHashMap.newKeySet();

  @EventListener
  public void onUnmeasuredCopyStarted(UnmeasuredCopyStartedEvent event) {
    var mediaFileId = event.mediaFileId();
    if (!filesWithARunningRaise.add(mediaFileId)) {
      count("already_moving");
      return;
    }

    try {
      raises.execute(() -> moveForward(mediaFileId));
    } catch (RejectedExecutionException _) {
      // The server is shutting down. The scan keeps its place until the next unmeasured copy.
      filesWithARunningRaise.remove(mediaFileId);
      count("cancelled");
    }
  }

  // The file leaves the set before its outcome counts, so a stream session that starts once the
  // outcome is visible raises the scan again.
  private void moveForward(UUID mediaFileId) {
    String outcome;
    try {
      outcome = raise(mediaFileId);
    } finally {
      filesWithARunningRaise.remove(mediaFileId);
    }

    count(outcome);
  }

  // Nothing waits for this thread, so the count is the only outcome of a raise that fails, for
  // whatever reason. A scan that cannot move keeps its place. A raise that fails after close shut
  // the executor down counts as cancelled, because close ends a raise by interrupting it.
  private String raise(UUID mediaFileId) {
    try {
      return outcomeOfRaise(
          priorities.tryRaisePriority(mediaFileId, BitrateScanPriority.COPIED_BY_STREAM_SESSION));
    } catch (RuntimeException failure) {
      if (raises.isShutdown()) {
        return "cancelled";
      }

      log.warn("Could not move the bitrate scan of media file {} forward", mediaFileId, failure);
      return "failed";
    }
  }

  private static String outcomeOfRaise(boolean moved) {
    if (moved) {
      return "moved";
    }

    return "unchanged";
  }

  private void count(String outcome) {
    meterRegistry.counter(MOVED_SCANS_METRIC, "outcome", outcome).increment();
  }

  /**
   * Interrupts every started raise, so a shutdown never waits for a scan's row or a connection, and
   * waits up to one second. PostgreSQL ignores the interrupt while waiting, so a raise can still
   * land.
   */
  @Override
  public void close() {
    raises.shutdownNow();
    try {
      if (!raises.awaitTermination(CLOSE_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
        log.warn("A raise of a bitrate scan still ran {} after its interrupt", CLOSE_BOUND);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
