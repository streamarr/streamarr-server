package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session started with, which nothing changes later. {@code command} is empty once
 * a stream request started it again (ADR 0119): without the capability declaration and streaming
 * options, the playback session decides no other stream session.
 */
@Builder
record PlaybackSessionOrigin(
    @NonNull UUID playbackSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull UUID mediaFileId,
    @NonNull VideoQuality requestedChoice,
    @NonNull StreamSessionRegistration firstStreamSession,
    @NonNull Optional<StartPlaybackSessionCommand> command) {

  boolean startedAgain() {
    return command.isEmpty();
  }

  /** The viewer chose HDR in a fixed quality. */
  boolean viewerChoseHdr() {
    return command
        .map(started -> ViewerLimits.of(started.options()))
        .flatMap(ViewerLimits::dynamicRangeChoice)
        .filter(DynamicRangeChoice.HDR::equals)
        .isPresent();
  }

  /** The tracks that {@code streamSession} plays to the playback session's client. */
  PlayedMedia mediaPlayedBy(@NonNull StreamSessionFacts streamSession) {
    return new PlayedMedia(
        streamSession, command.map(StartPlaybackSessionCommand::capabilityDeclaration));
  }
}
