package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer chose another track while {@code streamSessionId} played. A switch that starts a
 * stream session gives it the registration {@code next}.
 */
sealed interface TrackSwitchRequest {
  TrackSwitchId id();

  UUID streamSessionId();

  StreamSessionRegistration next();

  /** Why the server would refuse the stream session {@code next}, when that is certain already. */
  Optional<CreateStreamSessionRejection> startRefusal();

  @Builder(toBuilder = true)
  record Audio(
      @NonNull TrackSwitchId id,
      @NonNull UUID streamSessionId,
      @NonNull SwitchPlaybackAudioTrackCommand.Selection selection,
      @NonNull Duration position,
      // What the service looked up for this request, the latest last.
      @NonNull List<CopiedAudioEnd> lookedUp,
      @NonNull StreamSessionRegistration next,
      @NonNull Optional<CreateStreamSessionRejection> startRefusal)
      implements TrackSwitchRequest {

    public Audio {
      lookedUp = List.copyOf(lookedUp);
    }

    Audio with(@NonNull CopiedAudioEnd answer) {
      return toBuilder()
          .lookedUp(Stream.concat(lookedUp.stream(), Stream.of(answer)).toList())
          .build();
    }

    /** The answer to {@code query}, and to no other question. */
    Optional<CopiedAudioEnd> answerTo(@NonNull CopiedAudioEndQuery query) {
      return lookedUp.stream().filter(answer -> answer.query().equals(query)).findFirst();
    }
  }

  @Builder
  record Subtitle(
      @NonNull TrackSwitchId id,
      @NonNull UUID streamSessionId,
      @NonNull ChosenTrack.Subtitle track,
      @NonNull StreamSessionRegistration next,
      @NonNull Optional<CreateStreamSessionRejection> startRefusal)
      implements TrackSwitchRequest {}
}
