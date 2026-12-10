package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;

@Slf4j
public class PlaybackSessionService implements AutoCloseable {
  private final StreamingService streamingService;
  private final PlaybackAuthorityGate authorityGate;
  private final Executor executor;
  private final Optional<ExecutorService> ownedExecutor;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final Clock clock;
  private final ApplicationEventPublisher eventPublisher;
  private final ConcurrentHashMap<UUID, PlaybackSession> sessions = new ConcurrentHashMap<>();
  private final StreamSessionOwners streamOwners = new StreamSessionOwners();
  private final Object registration = new Object();
  private boolean closed;

  @Builder
  public PlaybackSessionService(
      @NonNull StreamingService streamingService,
      @NonNull PlaybackAuthorityGate authorityGate,
      Executor executor,
      int maximumFormatAttempts,
      Clock clock,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
    this.recoveryPolicy = new FormatRecoveryPolicy(maximumFormatAttempts);
    this.streamingService = streamingService;
    this.authorityGate = authorityGate;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    if (executor == null) {
      var owned = Executors.newVirtualThreadPerTaskExecutor();
      this.executor = owned;
      this.ownedExecutor = Optional.of(owned);
      return;
    }

    this.executor = executor;
    this.ownedExecutor = Optional.empty();
  }

  /**
   * Starts a playback session and its first format attempt. A capability declaration that the API
   * boundary refuses starts nothing and returns every reason together, and a named subtitle track
   * that is neither an image track nor extracted ends the first stream session.
   */
  public Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> start(
      @NonNull StartPlaybackSessionCommand command) {
    if (command.identity().profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    authorityGate.requireAllowed(command.identity(), command.identity().playbackAuthority());
    var declarationRejections =
        CapabilityDeclarationRules.rejectionsOf(command.capabilityDeclaration());
    if (!declarationRejections.isEmpty()) {
      return Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(declarationRejections));
    }

    var first =
        FormatAttemptPlanner.planTheFirstFormatAttempt(
            UUID.randomUUID(), requestedQuality(command));
    var playback = register(command, first);
    try {
      var outcome = streamingService.createSession(playback.commandFor(first));
      return switch (outcome) {
        case Outcome.Accepted(var session) when !holdsTheNamedSubtitleTrack(command, session) -> {
          streamingService.destroySession(session.getSessionId());
          discard(playback);
          yield Outcome.rejected(new StartPlaybackSessionRejection.SubtitleTrackNotExtracted());
        }
        case Outcome.Accepted(var session) -> {
          offerWhatTheSourceHolds(playback, session);
          settle(playback, session, first.playsWhenEncoding());
          yield Outcome.accepted(
              playback.snapshot().orElseThrow(PlaybackSessionClosedException::new));
        }
        case Outcome.Rejected(var rejections) -> {
          discard(playback);
          yield Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(rejections));
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  // As a switch does, a start names an image track, which the stream session burns in or the
  // client's layer draws, or a text track that the stream session serves.
  private static boolean holdsTheNamedSubtitleTrack(
      StartPlaybackSessionCommand command, StreamSession session) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return true;
    }

    var position = command.subtitleTrackPosition().getAsInt();
    return session.getMediaProbe().burnedInSubtitleAt(position).isPresent()
        || session.servesSubtitleTrackAt(position);
  }

  // Every format attempt plays the same source to the same declaration, so the first one fixes the
  // offered choices and the image subtitle tracks.
  private void offerWhatTheSourceHolds(PlaybackSession playback, StreamSession session) {
    var offered =
        QualityTier.offeredChoicesFor(
            session.getMediaProbe(), playback.command.capabilityDeclaration());
    var imageSubtitleTracks = ImageSubtitleTrack.allOf(session.getMediaProbe());
    locked(
        playback,
        () -> {
          playback.offeredChoices = offered;
          playback.imageSubtitleTracks = imageSubtitleTracks;
          return true;
        });
  }

  // A missing quality is Auto.
  private static VideoQuality requestedQuality(StartPlaybackSessionCommand command) {
    return Optional.ofNullable(command.options().quality()).orElse(VideoQuality.AUTO);
  }

  private PlaybackSession register(
      StartPlaybackSessionCommand command, PlannedStreamSession first) {
    synchronized (registration) {
      if (closed) {
        throw new PlaybackSessionClosedException();
      }

      var childId = first.streamSessionId();
      var playback =
          PlaybackSession.builder()
              .id(UUID.randomUUID())
              .command(command)
              .requestedChoice(requestedQuality(command))
              .clock(clock)
              .recoveryPolicy(recoveryPolicy)
              .streamOwners(streamOwners)
              .choice(first.playsWhenCopying())
              .encodeChoice(first.playsWhenEncoding())
              .softwareEncodeCodecFamily(first.softwareEncodeCodecFamily())
              .current(new PlaybackFormatAttempt.Pending(childId))
              .viewerChoices(
                  ViewerChoices.startingOn(startingChoiceOf(command), command.startPosition()))
              .lastAccessedAt(clock.instant())
              .build();
      playback.streamIds.add(childId);
      sessions.put(playback.id, playback);
      streamOwners.add(childId, playback);
      return playback;
    }
  }

  /**
   * Refuses a caller who may not play, as {@link #start} does. It reads no playback session, so its
   * answer says nothing about one.
   */
  public void requirePlaybackAuthority(@NonNull AuthenticatedIdentity identity) {
    authorityGate.requireAllowed(identity, identity.playbackAuthority());
  }

  public Optional<PlaybackSessionSnapshot> access(@NonNull PlaybackSessionRequest request) {
    return accessibleSession(request.playbackSessionId(), request.identity())
        .flatMap(PlaybackSession::snapshot);
  }

  public Optional<PlaybackSessionSnapshot> reportFormatFailure(
      @NonNull ReportPlaybackFormatFailureCommand command) {
    return accessibleSession(command.playbackSessionId(), command.identity())
        .flatMap(
            playback -> {
              playback
                  .clientReportedAFormatError(
                      new StreamSessionFailure.ClientReportedFormatError(
                          command.streamSessionId(), command.reason()))
                  .ifPresent(this::scheduleAfterChange);
              return playback.snapshot();
            });
  }

  /**
   * Stores the viewer's audio track and replaces a stream session that cannot play it at the
   * viewer's position, spending no format attempt (ADR 0043): direct play (ADR 0045), HLS without
   * the track as a rendition, or HLS whose forced image track changes with the audio (ADR 0097).
   */
  public Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchAudioTrack(
      @NonNull SwitchPlaybackAudioTrackCommand command) {
    if (command.position().isNegative()) {
      return Outcome.rejected(
          new AudioTrackSwitchRejection.StreamSessionRefused(
              new CreateStreamSessionRejection.StartPositionOutOfRange()));
    }

    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    var track = new ChosenTrack.Audio(command.audioTrackPosition(), command.position());
    return switch (playback.switchAudioTrack(command.streamSessionId(), track)) {
      case Outcome.Accepted(var trackSwitch) ->
          audioTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
      case Outcome.Rejected(var rejections) -> Outcome.rejected(rejections);
    };
  }

  private static Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection>
      audioTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new AudioTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed(),
                      ReplacementFailure.TrackNotServed() ->
                      new AudioTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new AudioTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new AudioTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
  }

  /**
   * Replaces a stream session that does not play the chosen track with one at the viewer's
   * position, spending no format attempt (ADR 0043). One that plays it already plays on, and the
   * choice holds for later format attempts.
   */
  Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      @NonNull SwitchPlaybackSubtitleTrackCommand command) {
    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    var track = new ChosenTrack.Subtitle(choiceOf(command), command.position());
    var trackSwitch = playback.switchSubtitleTrack(command.streamSessionId(), track);
    return subtitleTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
  }

  private static Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection>
      subtitleTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed() ->
                      new SubtitleTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.TrackNotServed() ->
                      new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new SubtitleTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startTrackSwitch(
      PlaybackSession playback, TrackSwitch trackSwitch) {
    return switch (trackSwitch) {
      case TrackSwitch.Unchanged() -> playback.currentSnapshot();
      case TrackSwitch.StartsBeside(var id) ->
          answeringOnce(playback, id, () -> startReplacement(playback, id));
      case TrackSwitch.StartsAfter(var id) ->
          answeringOnce(playback, id, () -> startAfterTheEncode(playback, id));
    };
  }

  // The switch's call reads the switch until it returns or throws, so the switch stays readable.
  private <T> T answeringOnce(PlaybackSession playback, TrackSwitchId id, Supplier<T> call) {
    try {
      return call.get();
    } finally {
      playback.answered(id);
    }
  }

  private static SubtitleTrackChoice choiceOf(SwitchPlaybackSubtitleTrackCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.Off();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  private static SubtitleTrackChoice startingChoiceOf(StartPlaybackSessionCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.LanguagePreferences();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  // The encode ended to make room, so nothing plays once the replacement fails to start: a stream
  // session on the earlier choice starts in its place, or playback ends with the earlier choice's
  // own stream session failure (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startAfterTheEncode(
      PlaybackSession playback, TrackSwitchId id) {
    var replacement = playback.formatAttemptOf(id);
    changed(playback);
    startFormatAttempt(replacement);
    return playback.answerAfterTheEncode(id);
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    var outcome =
        abandoningTheReplacementIfItThrows(playback, id, () -> createReplacement(playback, id));
    return switch (outcome) {
      case Outcome.Accepted(var session) -> completeReplacement(playback, id, session);
      case Outcome.Rejected(var failures) -> {
        abandonReplacement(playback, id, failures.getFirst());
        yield playback.answerOf(id);
      }
    };
  }

  // A transcode that cannot start fails the replacement alone, so the switch's outcome names it.
  private Outcome<StreamSession, ReplacementFailure> createReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    try {
      return streamingService
          .createSession(playback.commandBeside(id))
          .fold(
              Outcome::accepted,
              rejections ->
                  Outcome.rejected(
                      new ReplacementFailure.StreamSessionRefused(rejections.getFirst())));
    } catch (TranscodeException failure) {
      log.warn(
          "The stream session of a track switch failed to start for playback session {}",
          playback.id,
          failure);
      return Outcome.rejected(new ReplacementFailure.StreamSessionFailed());
    }
  }

  // No call reads the answer of a switch whose start threw.
  private <T> T abandoningTheReplacementIfItThrows(
      PlaybackSession playback, TrackSwitchId id, Supplier<T> start) {
    try {
      return start.get();
    } catch (RuntimeException failure) {
      try {
        abandonReplacement(playback, id, new ReplacementFailure.StreamSessionFailed());
      } catch (RuntimeException cleanupFailure) {
        suppress(failure, cleanupFailure);
      }

      throw failure;
    }
  }

  // The replaced stream session ends after the replacement became current, so the replacement
  // can fail and return to the earlier choice before the switch answers.
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> completeReplacement(
      PlaybackSession playback, TrackSwitchId id, StreamSession session) {
    switch (playback.replacementStarted(id, session)) {
      case EndedReplacement.Completed(var replacedId, var continuation) -> {
        destroyThenStartTheRecovery(replacedId, continuation);
        if (continuation.isEmpty()) {
          changed(playback);
        }
      }
      case EndedReplacement.Abandoned(var streamSessionId, var recovery) ->
          destroyThenStartTheRecovery(streamSessionId, recovery);
    }

    return playback.answerOf(id);
  }

  // The recovery that the replacement held back is reserved as the replacement is taken. Another
  // switch that arrives while its stream session is destroyed then finds a format attempt that
  // starts, and changes nothing.
  private void abandonReplacement(
      PlaybackSession playback, TrackSwitchId id, ReplacementFailure failure) {
    var abandoned = playback.replacementFailed(id, failure);
    destroyThenStartTheRecovery(abandoned.streamSessionId(), abandoned.recovery());
  }

  // The replacement's stream session can hold the transcode slot that the recovery needs, so it
  // goes first. The recovery is reserved already, so it starts even when that cleanup throws.
  private void destroyThenStartTheRecovery(
      UUID streamSessionId, Optional<FormatAttemptReservation> recovery) {
    try {
      streamingService.destroySession(streamSessionId);
    } finally {
      recovery.ifPresent(this::scheduleAfterChange);
    }
  }

  public void close(@NonNull PlaybackSessionRequest request) {
    accessibleSession(request.playbackSessionId(), request.identity()).ifPresent(this::discard);
  }

  private Optional<PlaybackSession> accessibleSession(
      UUID playbackSessionId, AuthenticatedIdentity identity) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return Optional.empty();
    }

    if (identity.profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    var owner = playback.command.identity().playbackAuthority();
    if (!identity.playbackAuthority().equals(owner)) {
      return Optional.empty();
    }

    authorityGate.requireAllowed(identity, owner);
    return Optional.of(playback);
  }

  /** Rolls back an unpublished start, including any format attempt already reserved. */
  public void abandonStart(@NonNull UUID playbackSessionId) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return;
    }

    discard(playback);
  }

  @Override
  public void close() {
    try {
      closeAll();
    } finally {
      ownedExecutor.ifPresent(ExecutorService::close);
    }
  }

  public void closeOwningStream(@NonNull UUID streamSessionId) {
    var owner = streamOwners.ownerOf(streamSessionId);
    if (owner.isEmpty()) {
      return;
    }

    destroyChildren(
        removeIf(
            owner.get(), current -> current.current.streamSessionId().equals(streamSessionId)));
  }

  public void closeMediaFiles(@NonNull Set<UUID> mediaFileIds) {
    discardMatching(playback -> mediaFileIds.contains(playback.command.mediaFileId()));
  }

  public void reapExpired(@NonNull Instant now, @NonNull Duration retention) {
    discardMatching(playback -> lastActivity(playback).plus(retention).isBefore(now));
  }

  public void closeAll() {
    synchronized (registration) {
      closed = true;
    }

    discardMatching(_ -> true);
  }

  private Instant lastActivity(PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getLastAccessedAt().isAfter(playback.lastAccessedAt)) {
      return session.getLastAccessedAt();
    }

    return playback.lastAccessedAt;
  }

  @EventListener
  public void onVideoCopyOutputMismatch(@NonNull VideoCopyOutputMismatchEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch()));
  }

  /** A copy that ran short while a source stream still has media fails as a copy does. */
  @EventListener
  public void onCopiedVariantRanShort(@NonNull CopiedVariantRanShortEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch()));
  }

  /**
   * A copied stream without samples fails every replacement attempt the same way, so the named
   * streams end early in the next format attempt's decision (ADR 0094).
   */
  @EventListener
  public void onCopiedStreamsWithoutSamples(@NonNull CopiedStreamsWithoutSamplesEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopiedStreamsWithoutSamples(
            event.streamSessionId(),
            event.streamIndexes(),
            event.namesCopiedVideoOrMultiplexedTrack()));
  }

  /**
   * A Dolby Vision copy whose conversion the worker cannot finish falls back to the copy with Dolby
   * Vision stripped, as one that the client rejects does (streamarr/streamarr-server#651, ADR
   * 0052).
   */
  @EventListener
  public void onDolbyVisionConversionFailed(@NonNull DolbyVisionConversionFailedEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.streamSessionId(), new PlaybackSessionFailure.DolbyVisionConversionFailed()));
  }

  /**
   * Fails the playback session without another format attempt, which would fail the same way. A
   * segment over the cap on the segment list starts a new format attempt instead, as a failed copy
   * does, because that attempt's stream session encodes on the plain grid (ADR 0037).
   */
  @EventListener
  public void onTerminalTranscodeFailure(@NonNull TerminalTranscodeFailureEvent event) {
    handleJobFailure(failureOf(event));
  }

  private static StreamSessionFailure failureOf(TerminalTranscodeFailureEvent event) {
    var failedId = event.streamSessionId();
    return switch (event.failure()) {
      case OUTPUT_MISMATCH ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.OutputMismatch());
      case INVALID_SPECIFICATION ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.InvalidSpecification());
      case DOLBY_VISION_CONVERSION_FAILED ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.DolbyVisionConversionFailed());
      case SEGMENT_CAP_EXCEEDED, COPIED_STREAMS_WITHOUT_SAMPLES ->
          new StreamSessionFailure.CopyFailed(
              failedId, new PlaybackSessionFailure.OutputMismatch());
      case FIRST_SEGMENT_OPENED_LATE ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.FirstSegmentOpenedLate());
    };
  }

  private void handleJobFailure(StreamSessionFailure failure) {
    var failedId = failure.streamSessionId();
    var owner = streamOwners.ownerOfAFailedStreamSession(failedId);
    if (owner.isEmpty()) {
      return;
    }

    var playback = owner.get();
    try {
      if (allowsRecovery(playback)) {
        var reported =
            ReportedStreamSession.builder()
                .session(findFailedStreamSession(playback, failedId))
                .endedNormally(endedNormally(failedId))
                .build();
        playback.workerReportedAFailure(failure, reported).ifPresent(this::scheduleAfterChange);
      }
    } catch (RuntimeException exception) {
      discardAfterFailure(playback, exception);
      log.warn("Playback recovery failed for session {}", playback.id, exception);
    }
  }

  /**
   * Continues the requested variant's encode on the software encoder of the same codec family in a
   * new format attempt, which the client reopens at the same position (ADR 0044). It spends no
   * format attempt, and no worker with room for it ends the playback session.
   */
  @EventListener
  public void onRequestedVariantHardwareEncoderFailed(
      @NonNull RequestedVariantHardwareEncoderFailedEvent event) {
    handleJobFailure(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(event.streamSessionId()));
  }

  private boolean endedNormally(UUID reportedStreamId) {
    return streamingService
        .findSession(reportedStreamId)
        .flatMap(StreamSession::getNormalEnd)
        .isPresent();
  }

  // The reservation changed the current format attempt, so listeners hear of it before the next
  // format attempt starts.
  private void scheduleAfterChange(FormatAttemptReservation work) {
    changed(work.playback());
    schedule(work);
  }

  private void schedule(FormatAttemptReservation work) {
    try {
      executor.execute(() -> startFormatAttempt(work));
    } catch (RejectedExecutionException failure) {
      failFormatAttempt(work, failure, true);
    }
  }

  private void startFormatAttempt(FormatAttemptReservation work) {
    var playback = work.playback();
    var switchStreamSessionId = switchStreamSessionOf(work);
    try {
      if (!allowsRecovery(playback)) {
        return;
      }

      streamingService.destroySession(work.retiredStreamId());
      var pendingAttempt =
          work.next().filter(attempt -> playback.isPending(attempt.streamSessionId()));
      if (pendingAttempt.isEmpty()) {
        return;
      }

      var next = pendingAttempt.orElseThrow();
      var streamId = next.streamSessionId();
      var outcome = streamingService.createSession(playback.commandFor(next));
      switch (outcome) {
        case Outcome.Accepted(var session) -> settle(playback, session, next.playsWhenEncoding());
        case Outcome.Rejected(var rejections) -> {
          refused(work, switchStreamSessionId, rejections.getFirst());
          streamingService.destroySession(streamId);
        }
      }
    } catch (RuntimeException failure) {
      if (failure instanceof TranscodeException
          && returnedToTheEarlierChoice(playback, switchStreamSessionId)) {
        return;
      }

      failFormatAttempt(work, failure, false);
    }
  }

  // The stream session of a switch whose encode ended, or of a switch's software continuation, that
  // fails to start returns the earlier choices (ADR 0106).
  private static Optional<UUID> switchStreamSessionOf(FormatAttemptReservation work) {
    var nextId = work.next().map(PlannedStreamSession::streamSessionId);
    if (work.trackSwitch().isPresent()) {
      return nextId;
    }

    return nextId.filter(work.playback()::startsATrackSwitch);
  }

  // The refusal of a switch's stream session after its encode ended belongs to that switch.
  private void refused(
      FormatAttemptReservation work,
      Optional<UUID> switchStreamSessionId,
      CreateStreamSessionRejection rejection) {
    var playback = work.playback();
    if (work.trackSwitch().isPresent()) {
      playback
          .trackSwitchRefused(work.trackSwitch().get(), rejection)
          .ifPresent(this::startFormatAttempt);
      return;
    }

    if (returnedToTheEarlierChoice(playback, switchStreamSessionId)) {
      return;
    }

    var refusedId = work.next().orElseThrow().streamSessionId();
    if (playback.streamSessionRefused(refusedId, rejection)) {
      changed(playback);
    }
  }

  private boolean returnedToTheEarlierChoice(
      PlaybackSession playback, Optional<UUID> switchStreamSessionId) {
    var returned = switchStreamSessionId.flatMap(playback::trackSwitchFailedToStart);
    returned.ifPresent(this::startFormatAttempt);
    return returned.isPresent();
  }

  private void failFormatAttempt(
      FormatAttemptReservation work, RuntimeException failure, boolean retireOld) {
    var nextId = work.next().map(PlannedStreamSession::streamSessionId);
    nextId.ifPresent(id -> failedToStart(work.playback(), id));
    var children = new HashSet<UUID>();
    nextId.ifPresent(children::add);
    if (retireOld) {
      children.add(work.retiredStreamId());
    }

    try {
      destroyChildren(children);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }

    log.warn("Format attempt failed for playback session {}", work.playback().id, failure);
  }

  private void failedToStart(PlaybackSession playback, UUID streamSessionId) {
    if (playback.streamSessionFailedToStart(streamSessionId)) {
      changed(playback);
    }
  }

  // Find the failed stream session before the lock, because the access check can call the
  // authorization service.
  private Optional<StreamSession> findFailedStreamSession(PlaybackSession playback, UUID streamId) {
    return streamingService.accessSession(
        PlaybackRequest.builder()
            .streamSessionId(streamId)
            .identity(playback.command.identity())
            .delivery(StreamDelivery.HLS)
            .build());
  }

  private boolean allowsRecovery(PlaybackSession playback) {
    boolean owned = locked(playback, () -> owns(playback));
    if (!owned) {
      return false;
    }

    try {
      return switch (authorityGate.decide(
          playback.command.identity(), playback.command.identity().playbackAuthority())) {
        case ALLOWED -> true;
        case DENIED, UNAVAILABLE -> {
          discard(playback);
          yield false;
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  private void discard(PlaybackSession playback) {
    destroyChildren(removeIf(playback, _ -> true));
  }

  private void discardAfterFailure(PlaybackSession playback, RuntimeException failure) {
    try {
      discard(playback);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }
  }

  private void discardMatching(Predicate<PlaybackSession> condition) {
    var children = new HashSet<UUID>();
    for (var playback : List.copyOf(sessions.values())) {
      children.addAll(removeIf(playback, condition));
    }

    destroyChildren(children);
  }

  private Set<UUID> removeIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    var removed = removeLockedIf(playback, condition);
    if (!removed.isEmpty()) {
      changed(playback);
    }

    return removed;
  }

  private Set<UUID> removeLockedIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    return locked(
        playback,
        () -> {
          if (!owns(playback) || !condition.test(playback)) {
            return Set.of();
          }

          playback.closed = true;
          sessions.remove(playback.id, playback);
          playback.streamIds.forEach(id -> streamOwners.remove(id, playback));
          playback
              .retiredStreamSessions
              .keySet()
              .forEach(id -> streamOwners.removeRetired(id, playback));
          return Set.copyOf(playback.streamIds);
        });
  }

  private void destroyChildren(Set<UUID> children) {
    RuntimeException failure = null;
    for (var id : children) {
      try {
        streamingService.destroySession(id);
      } catch (RuntimeException cleanupFailure) {
        if (failure == null) {
          failure = cleanupFailure;
          continue;
        }

        suppress(failure, cleanupFailure);
      }
    }

    if (failure != null) {
      throw failure;
    }
  }

  private static void suppress(RuntimeException failure, RuntimeException cleanupFailure) {
    if (failure != cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }

  private void settle(
      PlaybackSession playback, StreamSession session, PlayingChoice choiceWhenEncoding) {
    var settled = playback.streamSessionStarted(session, choiceWhenEncoding);
    if (!settled.adopted()) {
      streamingService.destroySession(session.getSessionId());
      return;
    }

    settled.continuation().ifPresentOrElse(this::scheduleAfterChange, () -> changed(playback));
  }

  private void changed(PlaybackSession playback) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(playback.id));
  }

  /** The activity of every open playback session. Reading it keeps no playback session open. */
  public List<PlaybackSessionActivity> activity() {
    return sessions.values().stream().map(this::activityOf).flatMap(Optional::stream).toList();
  }

  /** The activity of the playback session, or empty once it ended. */
  public Optional<PlaybackSessionActivity> activity(@NonNull UUID playbackSessionId) {
    return Optional.ofNullable(sessions.get(playbackSessionId)).flatMap(this::activityOf);
  }

  private Optional<PlaybackSessionActivity> activityOf(PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          if (!owns(playback)) {
            return Optional.empty();
          }

          return Optional.of(
              PlaybackSessionActivity.builder()
                  .playbackSessionId(playback.id)
                  .authority(playback.command.identity().playbackAuthority())
                  .mediaFileId(playback.command.mediaFileId())
                  .currentFormatAttempt(playback.current)
                  .decision(lastDecisionOf(playback))
                  .build());
        });
  }

  // A decision belongs to the current format attempt only while that attempt is ready.
  private static Optional<PlaybackDecision> lastDecisionOf(PlaybackSession playback) {
    if (!(playback.current instanceof PlaybackFormatAttempt.Ready)
        || playback.decisions.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(playback.decisions.getLast());
  }

  /** A client's timeline report changed what its playback session plays. */
  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    streamOwners.ownerOf(event.streamSessionId()).ifPresent(this::changed);
  }

  /**
   * A job attempt stored a media segment of a playback session's stream session: the stream session
   * of its current format attempt or of a pending replacement.
   */
  @EventListener
  public void onMediaSegmentStored(@NonNull MediaSegmentStoredEvent event) {
    clearTheStartingSwitch(event.streamSessionId());
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  // A switch's new stream session stores its first media segment, so it counts as started and a
  // later failure of it no longer returns to the earlier track (ADR 0106).
  private void clearTheStartingSwitch(UUID streamSessionId) {
    var owner = streamOwners.ownerOf(streamSessionId);
    if (owner.isEmpty()) {
      return;
    }

    owner.get().firstMediaSegmentStored(streamSessionId);
  }

  /** The requested variant of a playback session's stream session changed. */
  @EventListener
  public void onRequestedVariantChanged(@NonNull RequestedVariantChangedEvent event) {
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  /**
   * The client fetched an audio rendition of another track (ADR 0043): the playback details (#751)
   * show that track's audio until the client fetches another track's audio rendition.
   */
  @EventListener
  public void onFetchedAudioTrackChanged(@NonNull FetchedAudioTrackChangedEvent event) {
    var owner = streamOwners.ownerOf(event.streamSessionId());
    if (owner.isEmpty()) {
      return;
    }

    var playback = owner.get();
    var replaced = locked(playback, () -> replaceDecisionForFetchedTrack(playback, event));
    if (replaced) {
      changed(playback);
    }
  }

  // A decision that already shows the fetched track stays as it is, so fetching the same track
  // twice announces the change once.
  private boolean replaceDecisionForFetchedTrack(
      PlaybackSession playback, FetchedAudioTrackChangedEvent event) {
    if (!owns(playback)) {
      return false;
    }

    var position = positionOfDecision(playback, event.streamSessionId());
    if (position.isEmpty()) {
      return false;
    }

    var index = position.getAsInt();
    var current = playback.decisions.get(index);
    var fetched =
        readyAttemptOf(playback, event.streamSessionId())
            .flatMap(session -> current.withFetchedAudioTrack(session, event.streamIndex()));
    if (fetched.isEmpty() || fetched.get().equals(current)) {
      return false;
    }

    playback.decisions.set(index, fetched.get());
    return true;
  }

  private static OptionalInt positionOfDecision(PlaybackSession playback, UUID streamSessionId) {
    for (var position = 0; position < playback.decisions.size(); position++) {
      if (playback.decisions.get(position).streamSessionId().equals(streamSessionId)) {
        return OptionalInt.of(position);
      }
    }

    return OptionalInt.empty();
  }

  private static Optional<StreamSession> readyAttemptOf(
      PlaybackSession playback, UUID streamSessionId) {
    return playback.readyAttempts.stream()
        .filter(session -> session.getSessionId().equals(streamSessionId))
        .findFirst();
  }

  private void announceProducedRangeMayHaveMoved(UUID streamSessionId) {
    streamOwners
        .ownerOf(streamSessionId)
        .ifPresent(
            playback ->
                eventPublisher.publishEvent(new ProducedRangeMayHaveMovedEvent(playback.id)));
  }

  private static boolean owns(PlaybackSession playback) {
    return !playback.closed;
  }

  private static <T> T locked(PlaybackSession playback, Supplier<T> action) {
    return playback.locked(action);
  }
}
