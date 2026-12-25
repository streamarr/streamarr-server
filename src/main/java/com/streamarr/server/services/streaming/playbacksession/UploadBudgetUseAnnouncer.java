package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Announces this server instance's playback sessions over the internet again when their use of the
 * upload budget can have changed: after each change of the setting, and when their stream session
 * is suspended or resumes (ADR 0104). Listeners read the current state.
 */
@Slf4j
public class UploadBudgetUseAnnouncer {

  private final ServerSettingsService serverSettings;
  private final PlaybackSessionService playbackSessions;
  private final OtherHolders otherHolders;
  private final ApplicationEventPublisher eventPublisher;
  private final ContainedFailureMetrics containedFailures;
  // On the thread that committed a change, listeners would still read the setting as its
  // transaction left it, and miss a later change. So announcements run elsewhere.
  private final Executor announcementExecutor;

  @Builder
  UploadBudgetUseAnnouncer(
      @NonNull ServerSettingsService serverSettings,
      @NonNull PlaybackSessionService playbackSessions,
      @NonNull OtherHolders otherHolders,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull ContainedFailureMetrics containedFailures,
      Executor announcementExecutor) {
    this.serverSettings = serverSettings;
    this.playbackSessions = playbackSessions;
    this.otherHolders = otherHolders;
    this.eventPublisher = eventPublisher;
    this.containedFailures = containedFailures;
    this.announcementExecutor =
        announcementExecutor == null ? Thread::startVirtualThread : announcementExecutor;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onServerSettingChanged(@NonNull ServerSettingChangedEvent event) {
    switch (event.setting()) {
      case UPLOAD_BUDGET -> announceAfterASettingChange();
    }
  }

  /** Announces the playback session that plays the stream session now, while the budget is on. */
  @EventListener
  public void onStreamSessionSuspensionChanged(@NonNull StreamSessionSuspensionChangedEvent event) {
    announcementExecutor.execute(
        () -> countAFailure(() -> announceASuspensionChange(event.registration())));
  }

  /**
   * Soon announces every playback session over the internet, whatever the setting is now: one that
   * started between two changes may show a use that no longer holds.
   */
  public void announceAfterASettingChange() {
    // With both stream sessions suspended, neither instance knows which one the viewer left.
    announcementExecutor.execute(() ->
        playedOverTheInternet()
            .filter(session -> !leftFor(otherHolders::hold, session))
            .forEach(session -> countAFailure(() -> announce(session))));
  }

  private void announceASuspensionChange(StreamSessionRegistration registration) {
    playedOverTheInternet()
        .filter(session -> session.getRegistration().equals(registration))
        .filter(session -> !leftFor(otherHolders::count, session))
        .filter(_ -> serverSettings.uploadBudget().internetUploadMegabitsPerSecond().isPresent())
        .forEach(this::announce);
  }

  private void countAFailure(Runnable announcement) {
    try {
      announcement.run();
    } catch (RuntimeException e) {
      log.warn("Could not announce how a playback session uses the upload budget now.", e);
      containedFailures.countUploadBudgetUseNoticeFailure();
    }
  }

  private void announce(StreamSession session) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(session.getPlaybackSessionId()));
  }

  private Stream<StreamSession> playedOverTheInternet() {
    return playbackSessions.activity().stream()
        .map(PlaybackSessionActivity::currentFormatAttempt)
        .filter(PlaybackFormatAttempt.Ready.class::isInstance)
        .map(PlaybackFormatAttempt.Ready.class::cast)
        .map(PlaybackFormatAttempt.Ready::session)
        .filter(session -> session.getNetworkRoute() == NetworkRoute.INTERNET);
  }

  // The gateway can move a playback session, and this server instance then keeps the suspended
  // stream session that it left. Its change would show viewers that one, not the one that plays.
  private static boolean leftFor(Predicate<UUID> anotherInstance, StreamSession session) {
    return session.isSuspended() && anotherInstance.test(session.getPlaybackSessionId());
  }
}
