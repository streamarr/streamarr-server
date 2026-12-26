package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toSet;

import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.SegmentFolderSpace;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@Builder
public class SessionReaper {

  // Below this free share of the segment folder's file system, idle sessions go before they expire.
  private static final double MINIMUM_FREE_FRACTION = 0.10;
  private static final String EVICTION_METRIC = "streamarr.streaming.disk_pressure_evictions";

  private final StreamingService streamingService;
  private final StreamingProperties properties;
  private final ProducerLifecycleService producerLifecycle;
  private final PlaybackSessionService playbackSessionService;
  private final ServerSettingsService serverSettings;
  private final SessionProgressRepository sessionProgress;
  private final OtherHolders otherHolders;
  private final SegmentFolderSpace segmentFolderSpace;
  private final MeterRegistry meterRegistry;
  private final ContainedFailureMetrics containedFailures;
  private final Clock clock;

  // The last change of each idle direct play's stored progress, as the latest sweep read it. A
  // playback session that another instance holds has no entry.
  private final Map<StreamSessionRegistration, Instant> progressReads = new ConcurrentHashMap<>();

  private enum ReportsElsewhere {
    ARRIVE,
    MISSING,
    UNKNOWN
  }

  @Scheduled(fixedDelayString = "${streaming.reaper-interval-ms:15000}")
  public void reapSessions() {
    var now = clock.instant();
    var retention = readRetention();
    // Without the retention nothing expires this sweep; suspension and eviction do not need it.
    var expiryCutoff = retention.map(now::minus).orElse(Instant.MIN);
    var sessions = streamingService.getAllSessions();
    for (var session : sessions) {
      try {
        processSession(session, now, expiryCutoff);
      } catch (RuntimeException e) {
        log.error("Failed to reap session {}", session.getStreamSessionId(), e);
      }
    }

    progressReads
        .keySet()
        .retainAll(sessions.stream().map(StreamSession::getRegistration).collect(toSet()));

    // After the stream sessions: a request keeps its stream session, and so its playback session.
    retention.ifPresent(duration -> reapExpiredPlayback(now, duration));
    evictIdleSessionsUnderDiskPressure(now);
  }

  // Dead producers are not the reaper's concern: detection and recovery happen at request time in
  // SegmentDeliveryCoordinator, and a dead producer nobody watches is just an idle session.
  private void processSession(StreamSession session, Instant now, Instant expiryCutoff) {
    if (session.getLastAccessedAt().isBefore(expiryCutoff)) {
      end(session.getRegistration(), expiryCutoff);
      return;
    }

    if (!isIdle(session, now)) {
      return;
    }

    var lastAccessCutoff = now.minus(properties.sessionTimeout());
    switch (reportsElsewhere(session, lastAccessCutoff)) {
      case ARRIVE -> resume(session);
      case MISSING -> suspend(session, lastAccessCutoff);
      case UNKNOWN -> {
        // The next sweep decides.
      }
    }
  }

  // One response of a direct play can outlast the session timeout, so only timeline reports show
  // that it plays (ADR 0104). The gateway can send them to an instance that only stores them. Once
  // another instance holds the playback session too, they no longer say which copy plays.
  private ReportsElsewhere reportsElsewhere(StreamSession session, Instant since) {
    if (session.getDelivery() != StreamDelivery.DIRECT_PLAY) {
      return ReportsElsewhere.MISSING;
    }

    if (otherHolders.hold(session.getPlaybackSessionId())) {
      progressReads.remove(session.getRegistration());
      return ReportsElsewhere.MISSING;
    }

    try {
      return storedProgressMoves(session, since)
          ? ReportsElsewhere.ARRIVE
          : ReportsElsewhere.MISSING;
    } catch (RuntimeException failure) {
      containedFailures.countStoredProgressReadFailure();
      log.warn("Failed to read a direct play's stored progress; the next sweep decides", failure);
      return ReportsElsewhere.UNKNOWN;
    }
  }

  // A suspended one needs a change since the sweep before. The first read after another instance
  // let the playback session go can still find the last report of the copy that played there.
  private boolean storedProgressMoves(StreamSession session, Instant since) {
    var changedAt =
        sessionProgress
            .findBySessionId(session.getStreamSessionId())
            .map(SessionProgress::getLastModifiedOn)
            .orElse(Instant.MIN);
    var readBefore = progressReads.put(session.getRegistration(), changedAt);
    var changedSinceThen = readBefore != null && !readBefore.equals(changedAt);
    return !changedAt.isBefore(since) && (changedSinceThen || !session.waitsForItsPlayer());
  }

  private void end(StreamSessionRegistration registration, Instant lastAccessCutoff) {
    if (streamingService.endSessionIfLastAccessedBefore(
        registration, lastAccessCutoff, playbackSessionService.closeOf(registration))) {
      log.info("Ended expired session {}", registration.streamSessionId());
    }
  }

  private void suspend(StreamSession session, Instant lastAccessCutoff) {
    if (session.waitsForItsPlayer()) {
      return;
    }

    if (producerLifecycle.suspendIfLastAccessedBefore(
        session.getRegistration(), lastAccessCutoff)) {
      log.info("Suspended idle session {}", session.getStreamSessionId());
    }
  }

  private void resume(StreamSession directPlay) {
    if (!directPlay.waitsForItsPlayer()) {
      return;
    }

    producerLifecycle.resumeDirectPlay(directPlay.getRegistration());
    log.info(
        "Resumed direct play {}, whose player reports to another server instance",
        directPlay.getStreamSessionId());
  }

  private Optional<Duration> readRetention() {
    try {
      return Optional.of(serverSettings.idleSegmentRetention());
    } catch (RuntimeException failure) {
      containedFailures.countRetentionReadFailure();
      log.warn("Failed to read the idle segment retention; no session expires this sweep", failure);
      return Optional.empty();
    }
  }

  private void evictIdleSessionsUnderDiskPressure(Instant now) {
    try {
      // A direct-play stream session stores no segments, so ending it frees no space.
      var oldestFirst =
          streamingService.getAllSessions().stream()
              .filter(session -> session.getDelivery() == StreamDelivery.HLS)
              .filter(session -> isIdle(session, now))
              .sorted(Comparator.comparing(StreamSession::getLastAccessedAt))
              .toList();
      for (var session : oldestFirst) {
        if (!isUnderDiskPressure()) {
          return;
        }

        evict(session.getRegistration());
      }
    } catch (UncheckedIOException failure) {
      containedFailures.countDiskSpaceReadFailure();
      log.warn("Failed to read the free space of the segment folder", failure);
    }
  }

  private boolean isUnderDiskPressure() {
    return segmentFolderSpace.freeFraction() < MINIMUM_FREE_FRACTION;
  }

  private void evict(StreamSessionRegistration registration) {
    var sessionId = registration.streamSessionId();
    var lastAccessCutoff = clock.instant().minus(properties.sessionTimeout());
    try {
      // The removal is one step with request access, so a session a player resumed stays.
      if (streamingService.evictSessionIfLastAccessedBefore(
          registration, lastAccessCutoff, playbackSessionService.closeOf(registration))) {
        log.info("Evicted idle session {} to free disk space", sessionId);
        meterRegistry.counter(EVICTION_METRIC).increment();
      }
    } catch (RuntimeException e) {
      log.error("Failed to evict session {}", sessionId, e);
    }
  }

  private void reapExpiredPlayback(Instant now, Duration retention) {
    try {
      playbackSessionService.reapExpired(now, retention);
    } catch (RuntimeException failure) {
      log.warn("Failed to reap expired logical playback sessions", failure);
    }
  }

  private boolean isIdle(StreamSession session, Instant now) {
    var idleSeconds = now.getEpochSecond() - session.getLastAccessedAt().getEpochSecond();
    return idleSeconds > properties.sessionTimeout().toSeconds();
  }
}
