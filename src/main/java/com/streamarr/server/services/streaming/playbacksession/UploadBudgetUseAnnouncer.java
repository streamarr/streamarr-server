package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.events.serversettings.UploadBudgetChangedEvent;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.serversettings.UploadBudgetSetting;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import java.util.Optional;
import java.util.concurrent.Executor;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Announces this server instance's playback sessions over the internet again when their use of the
 * upload budget changes: the budget turns on or off, or their stream session is suspended or
 * resumes (ADR 0104).
 */
@Slf4j
public class UploadBudgetUseAnnouncer {

  private final ServerSettingsService serverSettings;
  private final PlaybackSessionService playbackSessions;
  private final ApplicationEventPublisher eventPublisher;
  private final ContainedFailureMetrics containedFailures;
  // The thread that committed a change still reads the setting as its transaction left it, and
  // would miss a later change. So the checks run elsewhere.
  private final Executor checkExecutor;
  private AnnouncedBudget announced = AnnouncedBudget.UNKNOWN;

  private enum AnnouncedBudget {
    UNKNOWN,
    ON,
    OFF;

    private static AnnouncedBudget of(UploadBudgetSetting setting) {
      return setting.internetUploadMegabitsPerSecond().isPresent() ? ON : OFF;
    }
  }

  @Builder
  UploadBudgetUseAnnouncer(
      @NonNull ServerSettingsService serverSettings,
      @NonNull PlaybackSessionService playbackSessions,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull ContainedFailureMetrics containedFailures,
      Executor checkExecutor) {
    this.serverSettings = serverSettings;
    this.playbackSessions = playbackSessions;
    this.eventPublisher = eventPublisher;
    this.containedFailures = containedFailures;
    this.checkExecutor = checkExecutor == null ? Thread::startVirtualThread : checkExecutor;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void onApplicationReady() {
    checkForAChange();
  }

  @TransactionalEventListener(
      classes = UploadBudgetChangedEvent.class,
      phase = TransactionPhase.AFTER_COMMIT)
  public void onUploadBudgetChanged() {
    checkForAChange();
  }

  /** Announces the playback session that plays the stream session now, while the budget is on. */
  @EventListener
  public void onStreamSessionSuspensionChanged(@NonNull StreamSessionSuspensionChangedEvent event) {
    checkExecutor.execute(() -> check(() -> announceASuspensionChange(event.registration())));
  }

  /** Reads the setting soon, and announces the playback sessions if the budget turned on or off. */
  public void checkForAChange() {
    checkExecutor.execute(() -> check(this::announceAChange));
  }

  private void check(Runnable announcement) {
    try {
      announcement.run();
    } catch (RuntimeException e) {
      log.warn("Could not announce how the playback sessions use the upload budget now.", e);
      containedFailures.countUploadBudgetUseNoticeFailure();
    }
  }

  // One check at a time, so the last one reads the newest setting. A check that fails leaves the
  // announced state, so the next one announces the change.
  private synchronized void announceAChange() {
    var stored = AnnouncedBudget.of(serverSettings.uploadBudget());
    if (stored == announced) {
      return;
    }

    playbackSessions.activity().stream()
        .filter(activity -> playedOverTheInternet(activity).isPresent())
        .forEach(this::announce);
    announced = stored;
  }

  private void announceASuspensionChange(StreamSessionRegistration registration) {
    playbackSessions.activity().stream()
        .filter(
            activity -> playedOverTheInternet(activity).filter(registration::equals).isPresent())
        .filter(_ -> AnnouncedBudget.of(serverSettings.uploadBudget()) == AnnouncedBudget.ON)
        .forEach(this::announce);
  }

  private void announce(PlaybackSessionActivity activity) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(activity.playbackSessionId()));
  }

  private static Optional<StreamSessionRegistration> playedOverTheInternet(
      PlaybackSessionActivity activity) {
    return activity.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)
            && session.getNetworkRoute() == NetworkRoute.INTERNET
        ? Optional.of(session.getRegistration())
        : Optional.empty();
  }
}
