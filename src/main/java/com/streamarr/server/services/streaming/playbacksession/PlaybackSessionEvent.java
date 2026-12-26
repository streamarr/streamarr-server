package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * What a playback session hears of. An event that may start a stream session brings its {@code
 * next} registration.
 */
sealed interface PlaybackSessionEvent {

  /**
   * What the live stream sessions found as they played: where the current copy ran short, and
   * whether playback moved from the start position. It comes before every other event.
   */
  record StreamSessionFindings(@NonNull Optional<ShortCopy> shortCopy, boolean playbackMoved)
      implements PlaybackSessionEvent {}

  /**
   * The streaming service started {@code streamSession}. It is no longer {@code stillRegistered}
   * once a sweep ended it, which only a switch beside what plays has to ask.
   */
  record StreamSessionStarted(
      @NonNull StreamSessionFacts streamSession,
      boolean stillRegistered,
      @NonNull StreamSessionRegistration next)
      implements PlaybackSessionEvent {}

  record StreamSessionNotStarted(
      @NonNull StreamSessionRegistration registration,
      @NonNull NotStarted cause,
      @NonNull StreamSessionRegistration next)
      implements PlaybackSessionEvent {}

  sealed interface NotStarted {
    default PlaybackSessionFailure failure() {
      return switch (this) {
        case Refused(var rejection) -> new PlaybackSessionFailure.CreationRejected(rejection);
        case FailedToStart(), ServerFailed() -> new PlaybackSessionFailure.StartupFailed();
      };
    }

    /** The streaming service refused it. */
    record Refused(@NonNull CreateStreamSessionRejection rejection) implements NotStarted {}

    /** Its transcode cannot start. */
    record FailedToStart() implements NotStarted {}

    /** The server itself failed, so no other format attempt follows. */
    record ServerFailed() implements NotStarted {}
  }

  /**
   * The client reported that its player could not play the format of {@code streamSessionId}, whose
   * {@code playedVariant} the server names when it knows one. A stream session that the playback
   * session never started changes nothing.
   */
  record FormatErrorReported(
      @NonNull UUID streamSessionId,
      @NonNull Optional<String> playedVariant,
      @NonNull PlaybackFormatFailure reason,
      @NonNull StreamSessionRegistration next)
      implements PlaybackSessionEvent {}

  /**
   * A worker reported that a stream session failed. {@code reported} holds what the streaming
   * service held for that stream session before the playback session heard of it.
   */
  record WorkerReportedFailure(
      @NonNull StreamSessionFailure failure,
      @NonNull ReportedStreamSession reported,
      @NonNull StreamSessionRegistration next)
      implements PlaybackSessionEvent {}

  /**
   * The viewer asked for another track. {@code shown} is what readers get for the current format
   * attempt then, which the refusal of a switch that names another stream session tells. The
   * streaming service tells whether an encoded lower variant runs beside its copy.
   */
  record TrackSwitchRequested(
      @NonNull TrackSwitchRequest request,
      @NonNull PlaybackFormatAttempt shown,
      boolean lowerVariantRuns)
      implements PlaybackSessionEvent {}

  /** The call of the switch ended, also when it threw before it read an answer. */
  record TrackSwitchAnswered(@NonNull TrackSwitchId id) implements PlaybackSessionEvent {}

  record MediaSegmentStored(@NonNull StreamSessionRegistration registration)
      implements PlaybackSessionEvent {}

  /** The client fetched the audio rendition at {@code streamIndex} of {@code registration}. */
  record AudioTrackFetched(@NonNull StreamSessionRegistration registration, int streamIndex)
      implements PlaybackSessionEvent {}

  /** The copy of {@code registration} ran short where every source stream ended (ADR 0107). */
  record ShortCopyEndedNormally(@NonNull StreamSessionRegistration registration)
      implements PlaybackSessionEvent {}

  /** The stream session of a playback session that a stream request started again is there. */
  record StartedAgain() implements PlaybackSessionEvent {}

  /**
   * The playback session ended. That also happens when its first start failed or lacks the subtitle
   * track that the viewer named.
   */
  record Closed() implements PlaybackSessionEvent {}
}
