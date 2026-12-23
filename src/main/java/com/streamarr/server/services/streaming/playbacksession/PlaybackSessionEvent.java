package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.util.UUID;
import lombok.NonNull;

/**
 * What a playback session hears of. An event that may start a stream session brings its {@code
 * next} registration.
 */
sealed interface PlaybackSessionEvent {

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

    /** The streaming service refused it. */
    record Refused(@NonNull CreateStreamSessionRejection rejection) implements NotStarted {}

    /** Its transcode cannot start. */
    record FailedToStart() implements NotStarted {}

    /** The server itself failed, so no other format attempt follows. */
    record ServerFailed() implements NotStarted {}
  }

  /**
   * The client reported that its player could not play the format of {@code streamSessionId}. A
   * stream session that the playback session never started changes nothing.
   */
  record FormatErrorReported(
      @NonNull UUID streamSessionId,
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

  record FirstMediaSegmentStored(@NonNull StreamSessionRegistration registration)
      implements PlaybackSessionEvent {}

  /** The client fetched the audio rendition at {@code streamIndex} of {@code registration}. */
  record AudioTrackFetched(@NonNull StreamSessionRegistration registration, int streamIndex)
      implements PlaybackSessionEvent {}

  /** The copy of {@code registration} ran short where every source stream ended (ADR 0107). */
  record ShortCopyEndedNormally(@NonNull StreamSessionRegistration registration)
      implements PlaybackSessionEvent {}

  /** The stream session of a playback session that a stream request started again is there. */
  record StartedAgain() implements PlaybackSessionEvent {}

  record Closed() implements PlaybackSessionEvent {}
}
