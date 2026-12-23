package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

/**
 * What a playback session hears of. An event that may start a stream session brings its {@code
 * next} registration.
 */
sealed interface PlaybackSessionEvent {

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
