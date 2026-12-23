package com.streamarr.server.services.streaming.playbacksession;

import lombok.NonNull;

/**
 * What a stream session is to the playback session, which decides what its events change. After a
 * close only a retired one keeps its role.
 */
sealed interface StreamSessionRole
    permits CurrentFormatAttempt.Pending,
        CurrentFormatAttempt.Ready,
        RetiredStreamSession,
        StreamSessionRole.StartsBeside,
        StreamSessionRole.Unknown {

  /** {@code trackSwitch} starts it beside {@code playing}. */
  record StartsBeside(
      @NonNull OpenTrackSwitch trackSwitch, @NonNull CurrentFormatAttempt.Ready playing)
      implements StreamSessionRole {

    /** How it does there. */
    OpenTrackSwitch.StartingBeside stage() {
      return trackSwitch.beside().orElseThrow();
    }
  }

  /**
   * No failure of it changes anything. Its start can still bring the source's qualities. Its
   * refusal, or its failed start beside what plays, still answers its switch. One replaced before
   * its start or after its normal end (ADR 0107) is unknown, and so is a given-up switch's.
   */
  record Unknown() implements StreamSessionRole {}
}
