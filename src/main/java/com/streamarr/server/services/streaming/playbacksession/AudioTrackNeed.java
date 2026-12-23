package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.util.Optional;
import lombok.NonNull;

/** What the viewer's choice of an audio track needs from the playback session. */
sealed interface AudioTrackNeed {
  /** The stream session plays the track already, or it accepts no switch now. */
  record Nothing() implements AudioTrackNeed {}

  /** The player selects the rendition itself, which later format attempts start on. */
  record AnotherRendition(@NonNull ChosenTrack.Audio track, @NonNull Optional<AudioRendition> named)
      implements AudioTrackNeed {}

  /** Only another stream session plays the track, together with {@code subtitle}. */
  record AnotherStreamSession(
      @NonNull ChosenTrack.Audio track, @NonNull Optional<StreamInfo> subtitle)
      implements AudioTrackNeed {}

  /** A playback session started again decides no other stream session (ADR 0119). */
  record AnotherPlaybackSession() implements AudioTrackNeed {}

  record Refused(@NonNull AudioTrackSwitchRejection rejection) implements AudioTrackNeed {}
}
