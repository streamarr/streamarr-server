package com.streamarr.server.services.playbackreport;

import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.audit.SystemWork;
import java.time.Clock;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes each playback report 30 days after a viewer shared it (ADR 0088). Two servers that sweep
 * together delete each report once. A report that is in use waits for the next sweep.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class PlaybackReportRetentionSweeper {

  private static final Duration RETENTION = Duration.ofDays(30);

  private final PlaybackReportRepository playbackReportRepository;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;

  // A short initial delay: an instance restarted more often than the interval would never sweep.
  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  public void sweep() {
    SystemWork.runAsSystemActor(
        () -> transactionTemplate.executeWithoutResult(_ -> deleteOldReports()));
  }

  private void deleteOldReports() {
    var cutoff = clock.instant().minus(RETENTION);
    var deleted = playbackReportRepository.deleteSharedBefore(cutoff);
    if (deleted > 0) {
      log.info("Deleted {} playback reports shared before {}.", deleted, cutoff);
    }
  }
}
