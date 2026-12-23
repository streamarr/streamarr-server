package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.NonNull;

/** What a playback session hears of. Only an event changes its state. */
sealed interface PlaybackSessionEvent {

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
