package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.StreamingService;
import java.util.UUID;

/** What starts a playback session: the client, or a stream request that starts it again. */
enum PlaybackStart {
  BY_THE_CLIENT {
    @Override
    boolean startUnder(
        UUID playbackSessionId, PlaybackSessionService service, StreamingService streams) {
      var outcome =
          service.start(startPlaybackBuilder().playbackSessionId(playbackSessionId).build());
      if (outcome instanceof Outcome.Accepted<?, ?>) {
        return true;
      }

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse()));
      return false;
    }
  },
  BY_A_STREAM_REQUEST {
    @Override
    boolean startUnder(
        UUID playbackSessionId, PlaybackSessionService service, StreamingService streams) {
      var session = defaultSessionBuilder().playbackSessionId(playbackSessionId).build();
      service.startAgain(
          StartPlaybackSessionAgainCommand.builder()
              .playbackSessionId(playbackSessionId)
              .identity(identityFor(session.getAuthority()))
              .streamSession(session)
              .build());
      return streams.findSession(session.getStreamSessionId()).isPresent();
    }
  };

  /** Returns whether the start plays. Its only refusal names the ID that is in use. */
  abstract boolean startUnder(
      UUID playbackSessionId, PlaybackSessionService service, StreamingService streams);
}
