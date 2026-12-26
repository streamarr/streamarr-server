package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.services.streaming.activestream.ActiveStream;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;

/** Every nullable field is null when the active stream has no such value. */
@Builder(toBuilder = true)
public record ActiveStreamDto(
    String playbackSessionId,
    ProfileDto profile,
    String deviceName,
    String mediaFileId,
    BaseCollectable<?> media,
    Integer positionSeconds,
    String state,
    PlaybackDecisionDto decision,
    MediaTimeRangeDto producedRange,
    List<String> workers)
    implements ActiveStreamChangeDto {

  public record ProfileDto(String id, String name) {}

  /** The same stream without its media, unless these titles hold it. */
  public ActiveStreamDto namingOnly(Set<UUID> visibleTitles) {
    if (media == null || visibleTitles.contains(media.getId())) {
      return this;
    }

    return toBuilder().media(null).build();
  }

  public static ActiveStreamDto from(ActiveStream stream) {
    var timeline = stream.timeline();
    return ActiveStreamDto.builder()
        .playbackSessionId(stream.playbackSessionId().toString())
        .profile(new ProfileDto(stream.profileId().toString(), stream.profileName().orElse(null)))
        .deviceName(stream.deviceName().orElse(null))
        .mediaFileId(stream.mediaFileId().toString())
        .media(stream.media().orElse(null))
        .positionSeconds(timeline.map(ActiveStream.Timeline::positionSeconds).orElse(null))
        .state(timeline.map(played -> played.state().name()).orElse(null))
        .decision(stream.decision().map(PlaybackDecisionDto::from).orElse(null))
        .producedRange(stream.producedRange().map(MediaTimeRangeDto::from).orElse(null))
        .workers(stream.workers())
        .build();
  }
}
