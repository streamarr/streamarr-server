package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Tells each playback session whose stream session started before its media file's subtitle
 * extraction was stored that the extraction finished (ADR 0097). It tells each start of a stream
 * session once, however often the extraction's completion is replayed.
 */
public class SubtitleExtractionAnnouncer implements AutoCloseable {

  private static final Duration CLOSE_BOUND = Duration.ofSeconds(1);

  private final PlaybackSessionService playbackSessions;
  private final ReplacementSubtitleTracks replacementTracks;
  private final ApplicationEventPublisher eventPublisher;
  private final ContainedFailureMetrics containedFailures;
  // A listener runs where the change happened: a timeline report holds a database connection
  // there, and a failure there fails the start of a stream session. So the checks run elsewhere.
  private final Executor checkExecutor;
  private final Optional<ExecutorService> ownedExecutor;
  private final ConcurrentHashMap<UUID, Check> checks = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, StoreRead> lastReads = new ConcurrentHashMap<>();
  private volatile boolean checksCancelled;

  /** The stream session start that a playback session's last check read the store for. */
  private record StoreRead(StreamSessionRegistration registration, boolean told) {}

  // One check at a time for each playback session, so each start is told once. A change during a
  // check asks for one more, and a finished extraction for one that reads the store again.
  private enum Check {
    CHECKING,
    READING,
    CHECK_AGAIN,
    READ_AGAIN;

    private Check joining(Check running) {
      if (running == null) {
        return this;
      }

      if (this == READING || running == READ_AGAIN) {
        return READ_AGAIN;
      }

      return CHECK_AGAIN;
    }

    // Removing the entry ends the checks; a check that was asked for meanwhile keeps them running.
    private Check next() {
      return switch (this) {
        case READ_AGAIN -> READING;
        case CHECK_AGAIN -> CHECKING;
        case CHECKING, READING -> null;
      };
    }
  }

  @Builder
  SubtitleExtractionAnnouncer(
      @NonNull PlaybackSessionService playbackSessions,
      @NonNull ReplacementSubtitleTracks replacementTracks,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull ContainedFailureMetrics containedFailures,
      Executor checkExecutor) {
    this.playbackSessions = playbackSessions;
    this.replacementTracks = replacementTracks;
    this.eventPublisher = eventPublisher;
    this.containedFailures = containedFailures;
    if (checkExecutor == null) {
      var owned = Executors.newVirtualThreadPerTaskExecutor();
      this.checkExecutor = owned;
      this.ownedExecutor = Optional.of(owned);
      return;
    }

    this.checkExecutor = checkExecutor;
    this.ownedExecutor = Optional.empty();
  }

  @EventListener
  public void onSubtitleExtractionFinished(@NonNull SubtitleExtractionFinishedEvent event) {
    playbackSessions.activity().stream()
        .filter(activity -> activity.mediaFileId().equals(event.mediaFileId()))
        .forEach(activity -> ask(activity.playbackSessionId(), Check.READING));
  }

  // A stream session can read the store before the extraction is stored and become the current
  // one after the completion was announced, so each one is also checked when it becomes current.
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onPlaybackSessionChanged(@NonNull PlaybackSessionChangedEvent event) {
    ask(event.playbackSessionId(), Check.CHECKING);
  }

  private void ask(UUID playbackSessionId, Check asked) {
    var check = checks.compute(playbackSessionId, (_, running) -> asked.joining(running));
    if (check != asked) {
      return;
    }

    try {
      checkExecutor.execute(() -> checkUntilCurrent(playbackSessionId, asked));
    } catch (RejectedExecutionException _) {
      // The announcer closed with the server, and no client receives a notice after that.
      checks.remove(playbackSessionId);
    }
  }

  private void checkUntilCurrent(UUID playbackSessionId, Check first) {
    var check = first;
    do {
      check(playbackSessionId, check);
      check = checks.compute(playbackSessionId, (_, asked) -> asked.next());
    } while (check != null && !checksCancelled);
  }

  private void check(UUID playbackSessionId, Check check) {
    try {
      tellOnce(playbackSessionId, check);
    } catch (RuntimeException _) {
      // Nothing is known of the stream session now, so its next change reads the store again.
      lastReads.remove(playbackSessionId);
      containedFailures.countSubtitleExtractionNoticeFailure();
    }
  }

  private void tellOnce(UUID playbackSessionId, Check check) {
    var activity = playbackSessions.activity(playbackSessionId);
    if (activity.isEmpty()) {
      lastReads.remove(playbackSessionId);
      return;
    }

    // The announcer may have closed while this read waited, and a closed one reads no store.
    if (checksCancelled) {
      return;
    }

    startedWithoutAnExtraction(activity.get())
        .filter(session -> needsARead(playbackSessionId, session, check))
        .ifPresent(session -> readAndTell(playbackSessionId, session));
  }

  // Only a stream session that named no extraction when it started gains tracks from this one.
  private static Optional<StreamSession> startedWithoutAnExtraction(
      PlaybackSessionActivity activity) {
    if (activity.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getSubtitles().attemptId().isEmpty()) {
      return Optional.of(session);
    }

    return Optional.empty();
  }

  private boolean needsARead(UUID playbackSessionId, StreamSession session, Check check) {
    var last = lastReads.get(playbackSessionId);
    if (last == null || !last.registration().equals(session.getRegistration())) {
      return true;
    }

    return !last.told() && check == Check.READING;
  }

  private void readAndTell(UUID playbackSessionId, StreamSession session) {
    var registration = session.getRegistration();
    if (replacementTracks.of(session).isEmpty()) {
      lastReads.put(playbackSessionId, new StoreRead(registration, false));
      return;
    }

    // The playback session may have ended or changed its stream session while the store was read,
    // and the announcer may have closed while either read waited.
    if (!plays(playbackSessionId, registration) || checksCancelled) {
      return;
    }

    eventPublisher.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            playbackSessionId, registration.streamSessionId()));
    lastReads.put(playbackSessionId, new StoreRead(registration, true));
  }

  private boolean plays(UUID playbackSessionId, StreamSessionRegistration registration) {
    return playbackSessions
        .activity(playbackSessionId)
        .map(PlaybackSessionActivity::currentFormatAttempt)
        .filter(PlaybackFormatAttempt.Ready.class::isInstance)
        .map(PlaybackFormatAttempt::registration)
        .filter(registration::equals)
        .isPresent();
  }

  /**
   * Waits one second for the checks that run, then interrupts them. A check that still reads then
   * tells no stream session, and later changes and completions start none.
   */
  @Override
  public void close() {
    ownedExecutor.ifPresent(this::closeWithinTheBound);
  }

  private void closeWithinTheBound(ExecutorService checking) {
    checking.shutdown();
    try {
      if (!checking.awaitTermination(CLOSE_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
        cancelChecks(checking);
      }
    } catch (InterruptedException _) {
      cancelChecks(checking);
      Thread.currentThread().interrupt();
    }
  }

  private void cancelChecks(ExecutorService checking) {
    checksCancelled = true;
    checking.shutdownNow();
  }
}
