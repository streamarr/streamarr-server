package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.services.playbackreport.PlaybackReport;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;

/** The movie or episode is no part of it, because the server reads that one live. */
@Builder
public record PlaybackReportDto(
    String id,
    String sharedAt,
    Optional<String> readAt,
    String profileId,
    String profileName,
    String playbackSessionId,
    String streamSessionId,
    Optional<UUID> mediaFileId,
    Optional<String> note,
    String requestedChoice,
    String playbackChoice,
    Optional<String> formatChange,
    List<PlaybackDecisionDto> decisions,
    PlayerFigures player,
    Optional<ClientCapabilityDeclaration> capabilityDeclaration) {

  public static PlaybackReportDto from(PlaybackReport report) {
    var stored = report.stored();
    var decided = report.decided();
    return PlaybackReportDto.builder()
        .id(stored.id().toString())
        .sharedAt(stored.sharedAt().toString())
        .readAt(stored.readAt().map(Object::toString))
        .profileId(stored.profileId().toString())
        .profileName(stored.profileName())
        .playbackSessionId(stored.playbackSessionId().toString())
        .streamSessionId(stored.streamSessionId().toString())
        .mediaFileId(stored.mediaFileId())
        .note(stored.note())
        .requestedChoice(decided.requestedChoice().name())
        .playbackChoice(decided.playbackChoice().name())
        .formatChange(decided.formatChange().map(Enum::name))
        .decisions(decided.decisions().stream().map(PlaybackDecisionDto::from).toList())
        .player(stored.player())
        .capabilityDeclaration(stored.capabilityDeclaration())
        .build();
  }
}
