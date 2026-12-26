package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Active Stream Administration Service Tests")
class ActiveStreamAdministrationServiceTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService playbackSessions = playbackServiceBuilder(streams).build();
  private final AuthenticatedIdentity serverAdmin =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(serverAdmin);
  private final ActiveStreamAdministrationService service =
      new ActiveStreamAdministrationService(authorization, playbackSessions);
  private final StartPlaybackSessionCommand viewersStart = startPlaybackBuilder().build();

  @Test
  @DisplayName("Should end another viewer's stream and tell them why when a ServerAdmin ends it")
  void shouldEndAnotherViewersStreamAndTellThemWhyWhenAServerAdminEndsIt() {
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));

    service.administrativelyEndPlaybackSession(serverAdmin, playing.playbackSessionId());

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playbackSessions.access(playbackRequest(playing, viewersStart)))
        .hasValueSatisfying(ended ->
            assertThat(ended.currentFormatAttempt())
                .isEqualTo(
                    new PlaybackFormatAttempt.Failed(
                        playing.currentFormatAttempt().registration(),
                        new PlaybackSessionFailure.EndedByServerAdmin())));
    assertThat(authorization.recordedIntents())
        .containsExactly(new Intent.AdministrativelyEndPlaybackSession());
  }

  @Test
  @DisplayName(
      "Should refuse and leave the stream playing when the caller is not allowed to end it")
  void shouldRefuseAndLeaveTheStreamPlayingWhenTheCallerIsNotAllowedToEndIt() {
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));
    var playbackSessionId = playing.playbackSessionId();
    authorization.denyAll();

    assertThatThrownBy(
            () -> service.administrativelyEndPlaybackSession(serverAdmin, playbackSessionId))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(streams.getAllSessions()).hasSize(1);
    assertThat(playbackSessions.access(playbackRequest(playing, viewersStart))).contains(playing);
  }

  @Test
  @DisplayName("Should succeed and change nothing when nobody plays the playback session")
  void shouldSucceedAndChangeNothingWhenNobodyPlaysThePlaybackSession() {
    acceptedPlayback(playbackSessions.start(viewersStart));
    var unknown = UUID.randomUUID();

    assertThatCode(() -> service.administrativelyEndPlaybackSession(serverAdmin, unknown))
        .doesNotThrowAnyException();

    assertThat(streams.getAllSessions()).hasSize(1);
  }
}
