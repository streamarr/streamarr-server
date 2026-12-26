package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.activestream.ActiveStreamStates.streamElsewhere;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.exceptions.ServerInstanceUnreachableException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Active Stream Administration Service Tests")
class ActiveStreamAdministrationServiceTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService playbackSessions = playbackServiceBuilder(streams).build();
  private final AuthenticatedIdentity serverAdmin =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(serverAdmin);
  private final ActiveStreamSnapshots snapshots =
      new ActiveStreamSnapshots(new MutableClock(), _ -> {});
  private final StaticListableBeanFactory bridges = new StaticListableBeanFactory();
  private final ActiveStreamAdministrationService service =
      new ActiveStreamAdministrationService(
          authorization,
          playbackSessions,
          snapshots,
          bridges.getBeanProvider(PlaybackSessionEndBridge.class));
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

  @Test
  @DisplayName(
      "Should say that the stream plays on when another server instance plays it and NATS is not"
          + " connected")
  void shouldSayThatTheStreamPlaysOnWhenAnotherServerInstancePlaysItAndNatsIsNotConnected() {
    losingNats();
    var elsewhere = UUID.randomUUID();
    snapshots.keep(UUID.randomUUID(), List.of(streamElsewhere(elsewhere)));

    assertThatThrownBy(() -> service.administrativelyEndPlaybackSession(serverAdmin, elsewhere))
        .isInstanceOf(ServerInstanceUnreachableException.class);
  }

  // A playback session that moved here can still show in the snapshot of the instance it left.
  @Test
  @DisplayName(
      "Should succeed when the stream ends here although NATS is not connected and another server"
          + " instance's snapshot still names it")
  void shouldSucceedWhenTheStreamEndsHereAlthoughAnotherInstancesSnapshotStillNamesIt() {
    losingNats();
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));
    var moved = playing.playbackSessionId();
    snapshots.keep(UUID.randomUUID(), List.of(streamElsewhere(moved)));

    assertThatCode(() -> service.administrativelyEndPlaybackSession(serverAdmin, moved))
        .doesNotThrowAnyException();

    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should succeed when no server instance plays the stream and NATS is not connected")
  void shouldSucceedWhenNoServerInstancePlaysTheStreamAndNatsIsNotConnected() {
    losingNats();
    var unknown = UUID.randomUUID();

    assertThatCode(() -> service.administrativelyEndPlaybackSession(serverAdmin, unknown))
        .doesNotThrowAnyException();
  }

  private void losingNats() {
    bridges.addBean(
        "playbackSessionEndBridge",
        new PlaybackSessionEndBridge(
            new NatsMessaging(new NatsProperties("nats://not-connected")),
            new ServerInstance(),
            playbackSessions));
  }
}
