package com.streamarr.server.services.playbackreport;

import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.audit.SystemWork;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes each playback report 30 days after a viewer shared it (ADR 0088), with the Notifications
 * about it. Two servers that sweep together delete each report once. When a report or one of its
 * Notifications is in use, the next sweep deletes it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class PlaybackReportRetentionSweeper {

  /** The most reports that one transaction deletes. */
  static final int MOST_REPORTS_AT_ONCE = 500;

  private static final Duration RETENTION = Duration.ofDays(30);

  /**
   * Hardly a wait: a deletion that this sweep blocks must not become the loser of a deadlock, which
   * PostgreSQL looks for after a second.
   */
  private static final Duration LOCK_WAIT_LIMIT = Duration.ofMillis(10);

  private final PlaybackReportRepository playbackReportRepository;
  private final PlaybackReportNotifications notifications;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;

  // A short initial delay: an instance restarted more often than the interval would never sweep.
  @Scheduled(
      initialDelayString = "${playback-reports.retention-sweep-initial-delay:5m}",
      fixedDelayString = "PT1H")
  public void sweep() {
    SystemWork.runAsSystemActor(this::deleteOldReports);
  }

  private void deleteOldReports() {
    var cutoff = clock.instant().minus(RETENTION);
    var deleted = 0;
    try {
      var batch = deleteBatch(cutoff);
      while (batch > 0) {
        deleted += batch;
        batch = deleteBatch(cutoff);
      }
    } catch (PessimisticLockingFailureException _) {
      log.info("Another transaction holds Notifications about old playback reports.");
    }

    if (deleted > 0) {
      log.info("Deleted {} playback reports shared before {}.", deleted, cutoff);
    }
  }

  private int deleteBatch(Instant cutoff) {
    return Objects.requireNonNull(
        transactionTemplate.execute(_ -> {
          var deleted =
              playbackReportRepository.deleteSharedBefore(
                  cutoff, MOST_REPORTS_AT_ONCE, LOCK_WAIT_LIMIT);
          if (!deleted.isEmpty()) {
            notifications.reportsDeleted(deleted);
          }

          return deleted.size();
        }));
  }
}
