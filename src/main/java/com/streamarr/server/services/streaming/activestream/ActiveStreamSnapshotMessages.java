package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.services.streaming.ProtobufEnums.requiredFromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.toProtobuf;

import com.streamarr.identity.v1.Passport;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.services.streaming.PlaybackDecisionMessages;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/** Writes a server instance's active streams into its snapshot message and reads them back. */
final class ActiveStreamSnapshotMessages {

  private ActiveStreamSnapshotMessages() {}

  static ActiveStreamsSnapshotProto.ActiveStreamsSnapshot snapshotOf(
      UUID serverInstanceId, List<ActiveStreamState> streams) {
    return ActiveStreamsSnapshotProto.ActiveStreamsSnapshot.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .addAllActiveStreams(streams.stream().map(ActiveStreamSnapshotMessages::message).toList())
        .build();
  }

  /**
   * @throws IllegalArgumentException when the snapshot names a value that this server instance does
   *     not know
   */
  static List<ActiveStreamState> activeStreamsOf(
      ActiveStreamsSnapshotProto.ActiveStreamsSnapshot snapshot) {
    return snapshot.getActiveStreamsList().stream()
        .map(ActiveStreamSnapshotMessages::state)
        .toList();
  }

  private static ActiveStreamsSnapshotProto.ActiveStream message(ActiveStreamState stream) {
    var message =
        ActiveStreamsSnapshotProto.ActiveStream.newBuilder()
            .setPlaybackSessionId(stream.playbackSessionId().toString())
            .setPassport(
                Passport.newBuilder()
                    .setAccountId(stream.accountId().toString())
                    .setProfileId(stream.profileId().toString()))
            .setAuthSessionId(stream.authSessionId().toString())
            .setMediaFileId(stream.mediaFileId().toString())
            .addAllWorkers(stream.workers());
    stream.timeline().ifPresent(timeline -> message.setTimeline(timeline(timeline)));
    stream
        .decision()
        .ifPresent(decision -> message.setDecision(PlaybackDecisionMessages.toMessage(decision)));
    stream.producedRange().ifPresent(range -> message.setProducedRange(range(range)));
    stream.countedBitrate().ifPresent(message::setCountedBitrateBitsPerSecond);
    return message.build();
  }

  private static ActiveStreamState state(ActiveStreamsSnapshotProto.ActiveStream message) {
    return ActiveStreamState.builder()
        .playbackSessionId(UUID.fromString(message.getPlaybackSessionId()))
        .accountId(UUID.fromString(message.getPassport().getAccountId()))
        .profileId(UUID.fromString(message.getPassport().getProfileId()))
        .authSessionId(UUID.fromString(message.getAuthSessionId()))
        .mediaFileId(UUID.fromString(message.getMediaFileId()))
        .timeline(
            Optional.of(message)
                .filter(ActiveStreamsSnapshotProto.ActiveStream::hasTimeline)
                .map(stream -> timeline(stream.getTimeline())))
        .decision(
            Optional.of(message)
                .filter(ActiveStreamsSnapshotProto.ActiveStream::hasDecision)
                .map(stream -> PlaybackDecisionMessages.fromMessage(stream.getDecision())))
        .producedRange(
            Optional.of(message)
                .filter(ActiveStreamsSnapshotProto.ActiveStream::hasProducedRange)
                .map(stream -> range(stream.getProducedRange())))
        .workers(message.getWorkersList())
        .countedBitrate(countedBitrate(message))
        .build();
  }

  // An older server instance publishes no counted bitrate, and its streams count nothing.
  private static OptionalLong countedBitrate(ActiveStreamsSnapshotProto.ActiveStream message) {
    if (!message.hasCountedBitrateBitsPerSecond()) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(message.getCountedBitrateBitsPerSecond());
  }

  private static ActiveStreamsSnapshotProto.PlaybackTimeline timeline(
      ActiveStream.Timeline timeline) {
    return ActiveStreamsSnapshotProto.PlaybackTimeline.newBuilder()
        .setPositionSeconds(timeline.positionSeconds())
        .setState(toProtobuf(timeline.state(), ActiveStreamsSnapshotProto.PlaybackState.class))
        .build();
  }

  private static ActiveStream.Timeline timeline(
      ActiveStreamsSnapshotProto.PlaybackTimeline timeline) {
    return new ActiveStream.Timeline(
        timeline.getPositionSeconds(),
        requiredFromProtobuf(timeline.getState(), PlaybackState.class));
  }

  private static ActiveStreamsSnapshotProto.MediaTimeRange range(MediaTimeRange range) {
    return ActiveStreamsSnapshotProto.MediaTimeRange.newBuilder()
        .setStart(duration(range.start()))
        .setEnd(duration(range.end()))
        .build();
  }

  private static MediaTimeRange range(ActiveStreamsSnapshotProto.MediaTimeRange range) {
    return new MediaTimeRange(duration(range.getStart()), duration(range.getEnd()));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration duration(Duration duration) {
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(duration.getSeconds())
        .setNanos(duration.getNano())
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Duration duration(com.google.protobuf.Duration duration) {
    return Duration.ofSeconds(duration.getSeconds(), duration.getNanos());
  }
}
