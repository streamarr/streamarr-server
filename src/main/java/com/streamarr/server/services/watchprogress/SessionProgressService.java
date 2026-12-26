package com.streamarr.server.services.watchprogress;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.properties.WatchProgressProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.streaming.SaveWatchProgress;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.repositories.streaming.StreamSessionCompletion;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class SessionProgressService {

  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final ProducerLifecycleService producerLifecycle;
  private final SessionProgressRepository sessionProgressRepository;
  private final WatchHistoryRepository watchHistoryRepository;
  private final MediaFileRepository mediaFileRepository;
  private final WatchProgressProperties properties;
  private final ApplicationEventPublisher eventPublisher;

  @Transactional
  public void reportStreamSessionTimeline(
      AuthenticatedIdentity identity, UUID sessionId, int positionSeconds, PlaybackState state) {
    if (positionSeconds < 0) {
      return;
    }

    var profileId = identity.profileId();

    var held = runtimeRegistry.findById(sessionId);
    // The stored progress stands in for a stream session that moved to another server instance or
    // ended here.
    var reported =
        held.map(ReportedSession::of)
            .or(() -> sessionProgressRepository.findBySessionId(sessionId).map(ReportedSession::of))
            .orElseThrow(() -> new SessionNotFoundException(sessionId));
    // Return the same error for unowned and missing sessions to conceal their existence.
    // Log the ownership mismatch so operators can diagnose incorrect access attempts.
    if (!reported.profileId().equals(profileId)) {
      log.warn(
          "Timeline report for session {} rejected: profile {} does not own it",
          sessionId,
          profileId);
      throw new SessionNotFoundException(sessionId);
    }

    held.map(StreamSession::getRegistration)
        .ifPresent(registration -> updateHeldSession(registration, positionSeconds, state));

    var durationSeconds = reported.durationSeconds();
    if (durationSeconds <= 0) {
      return;
    }

    var percentComplete = Math.min(positionSeconds * 100.0 / durationSeconds, 100.0);
    var context =
        new PlaybackContext(
            sessionId, reported.mediaFileId(), positionSeconds, percentComplete, durationSeconds);

    if (state == PlaybackState.STOPPED) {
      handleStoppedPlayback(identity, context);
      return;
    }

    persistProgress(identity, context);
  }

  private void updateHeldSession(
      StreamSessionRegistration registration, int positionSeconds, PlaybackState state) {
    runtimeRegistry.updatePlaybackState(registration, positionSeconds, state);
    if (state == PlaybackState.PLAYING) {
      producerLifecycle.resumeDirectPlay(registration);
    }

    eventPublisher.publishEvent(new StreamSessionTimelineReportedEvent(registration));
  }

  /**
   * The playback session of the caller's stream session that this server instance holds. Empty for
   * any other stream session.
   */
  public Optional<UUID> playbackSessionOf(AuthenticatedIdentity identity, UUID streamSessionId) {
    return runtimeRegistry
        .findById(streamSessionId)
        .filter(session -> session.isOwnedBy(identity.profileId()))
        .map(StreamSession::getPlaybackSessionId);
  }

  // The owner, media file and media end of the stream session that a report names.
  private record ReportedSession(UUID profileId, UUID mediaFileId, int durationSeconds) {

    // Progress is measured against the media end, where the stream session's media ends. The
    // duration that a container header states can lie far past it, or be missing.
    private static ReportedSession of(StreamSession session) {
      return new ReportedSession(
          session.getAuthority().profileId(),
          session.getMediaFileId(),
          (int) session.getMediaEnd().toSeconds());
    }

    private static ReportedSession of(SessionProgress progress) {
      return new ReportedSession(
          progress.getProfileId(), progress.getMediaFileId(), progress.getDurationSeconds());
    }
  }

  private record PlaybackContext(
      UUID sessionId,
      UUID mediaFileId,
      int positionSeconds,
      double percentComplete,
      int durationSeconds) {}

  private void handleStoppedPlayback(AuthenticatedIdentity identity, PlaybackContext ctx) {
    var remainingSeconds = ctx.durationSeconds() - ctx.positionSeconds();
    var decision =
        evaluateStopDecision(ctx.percentComplete(), remainingSeconds, ctx.durationSeconds());

    switch (decision) {
      case DISCARD -> discardProgress(identity, ctx);
      case MARK_WATCHED -> markSessionWatched(identity, ctx);
      case PERSIST -> persistProgress(identity, ctx);
    }
  }

  private void discardProgress(AuthenticatedIdentity identity, PlaybackContext ctx) {
    if (sessionProgressRepository.deleteBySessionId(ctx.sessionId()) == 0) {
      return;
    }

    publishChange(identity, ctx);
  }

  private void markSessionWatched(AuthenticatedIdentity identity, PlaybackContext ctx) {
    var itemId = findItemId(ctx.mediaFileId());
    // A completion names an item. Keep the position of a file without one instead.
    if (itemId.isEmpty()) {
      persistProgress(identity, ctx);
      return;
    }

    var collectableId = itemId.get();
    var deleted = sessionProgressRepository.deleteBySessionId(ctx.sessionId());
    var saved =
        watchHistoryRepository.saveStreamSessionCompletion(
            StreamSessionCompletion.builder()
                .streamSessionId(ctx.sessionId())
                .profileId(identity.profileId())
                .collectableId(collectableId)
                .durationSeconds(ctx.durationSeconds())
                .build());
    if (deleted + saved == 0) {
      return;
    }

    publishChange(identity, collectableId);
  }

  private void persistProgress(AuthenticatedIdentity identity, PlaybackContext ctx) {
    var changed =
        sessionProgressRepository.upsertProgress(
            SaveWatchProgress.builder()
                .sessionId(ctx.sessionId())
                .profileId(identity.profileId())
                .mediaFileId(ctx.mediaFileId())
                .positionSeconds(ctx.positionSeconds())
                .percentComplete(ctx.percentComplete())
                .durationSeconds(ctx.durationSeconds())
                .build());
    if (!changed) {
      return;
    }

    publishChange(identity, ctx);
  }

  private void publishChange(AuthenticatedIdentity identity, PlaybackContext ctx) {
    findItemId(ctx.mediaFileId()).ifPresent(itemId -> publishChange(identity, itemId));
  }

  private void publishChange(AuthenticatedIdentity identity, UUID collectableId) {
    eventPublisher.publishEvent(
        WatchStateChangedEvent.builder()
            .accountId(identity.accountId())
            .profileId(identity.profileId())
            .itemIds(Set.of(collectableId))
            .build());
  }

  private Optional<UUID> findItemId(UUID mediaFileId) {
    return mediaFileRepository.findMediaIdByMediaFileId(mediaFileId);
  }

  private enum StopDecision {
    DISCARD,
    MARK_WATCHED,
    PERSIST
  }

  private StopDecision evaluateStopDecision(
      double percentComplete, int remainingSeconds, int durationSeconds) {
    if (isBelowResumeThreshold(percentComplete)) {
      return StopDecision.DISCARD;
    }

    if (hasReachedWatchedThreshold(percentComplete, remainingSeconds, durationSeconds)) {
      return StopDecision.MARK_WATCHED;
    }

    return StopDecision.PERSIST;
  }

  private boolean isBelowResumeThreshold(double percentComplete) {
    return percentComplete < properties.minPlayedPercent();
  }

  private boolean hasReachedWatchedThreshold(
      double percentComplete, int remainingSeconds, int durationSeconds) {
    return percentComplete >= properties.maxPlayedPercent()
        || (durationSeconds > properties.maxRemainingSeconds()
            && remainingSeconds <= properties.maxRemainingSeconds());
  }
}
