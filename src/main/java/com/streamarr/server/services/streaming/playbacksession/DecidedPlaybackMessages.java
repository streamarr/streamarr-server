package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.ProtobufEnums.fromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.requiredFromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.toProtobuf;

import com.streamarr.playback.v1.DecidedPlaybackProto;
import com.streamarr.playback.v1.PlaybackSessionProto;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.PlaybackDecisionMessages;
import lombok.NonNull;

/** Writes what the server decided for a playback session into its message and reads it back. */
public final class DecidedPlaybackMessages {

  private DecidedPlaybackMessages() {}

  public static DecidedPlaybackProto.DecidedPlayback toMessage(@NonNull DecidedPlayback decided) {
    var message =
        DecidedPlaybackProto.DecidedPlayback.newBuilder()
            .setRequestedChoice(quality(decided.requestedChoice()))
            .setPlaybackChoice(quality(decided.playbackChoice()))
            .addAllDecisions(
                decided.decisions().stream().map(PlaybackDecisionMessages::toMessage).toList());
    decided
        .formatChange()
        .ifPresent(change ->
            message.setFormatChange(
                toProtobuf(change, PlaybackSessionProto.PlaybackFormatChange.class)));
    return message.build();
  }

  /**
   * @throws IllegalArgumentException when the message names a value that this server instance does
   *     not know
   */
  public static DecidedPlayback fromMessage(@NonNull DecidedPlaybackProto.DecidedPlayback message) {
    return DecidedPlayback.builder()
        .requestedChoice(quality(message.getRequestedChoice()))
        .playbackChoice(quality(message.getPlaybackChoice()))
        .formatChange(fromProtobuf(message.getFormatChange(), PlaybackFormatChange.class))
        .decisions(
            message.getDecisionsList().stream().map(PlaybackDecisionMessages::fromMessage).toList())
        .build();
  }

  private static PlaybackSessionProto.VideoQuality quality(VideoQuality quality) {
    return toProtobuf(quality, PlaybackSessionProto.VideoQuality.class);
  }

  private static VideoQuality quality(PlaybackSessionProto.VideoQuality quality) {
    return requiredFromProtobuf(quality, VideoQuality.class);
  }
}
