package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.time.Instant;
import java.util.UUID;
import lombok.experimental.UtilityClass;

@UtilityClass
public class PlaybackSessionFixture {
  public static PlaybackSessionService.PlaybackSessionServiceBuilder playbackServiceBuilder(
      StreamingService streams) {
    return PlaybackSessionService.builder()
        .eventPublisher(_ -> {})
        .streamingService(streams)
        .authorityGate(new FakePlaybackAuthorityGate())
        .executor(Runnable::run)
        .maximumFormatAttempts(2);
  }

  public static StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder
      startPlaybackBuilder() {
    return StartPlaybackSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .capabilityDeclaration(
            ClientCapabilityDeclarationFixture.defaultDeclarationBuilder().build())
        .networkRoute(NetworkRoute.INTERNET);
  }

  /** The same start as {@code command}, under a playback session ID of its own. */
  public static StartPlaybackSessionCommand underANewPlaybackSessionId(
      StartPlaybackSessionCommand command) {
    return StartPlaybackSessionCommand.builder()
        .networkRoute(NetworkRoute.INTERNET)
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(command.mediaFileId())
        .identity(command.identity())
        .options(command.options())
        .capabilityDeclaration(command.capabilityDeclaration())
        .startPosition(command.startPosition())
        .subtitleTrackPosition(command.subtitleTrackPosition())
        .build();
  }

  public static PlaybackSessionRequest playbackRequest(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .identity(command.identity())
        .build();
  }

  /** Ends the stream session as a sweep does, which closes the playback session that plays it. */
  public static void endBySweep(
      StreamingService streams, PlaybackSessionService playback, StreamSession session) {
    var registration = session.getRegistration();
    streams.endSessionIfLastAccessedBefore(
        registration, Instant.MAX, playback.closeOf(registration));
  }

  public static PlaybackSessionSnapshot acceptedPlayback(
      Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> outcome) {
    return outcome.fold(
        snapshot -> snapshot,
        rejection -> {
          throw new AssertionError(rejection);
        });
  }
}
