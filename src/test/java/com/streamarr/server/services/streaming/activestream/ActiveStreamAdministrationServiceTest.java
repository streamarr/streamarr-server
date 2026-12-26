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
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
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
import java.time.Duration;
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
  private final MutableClock clock = new MutableClock();
  private final ActiveStreamSnapshots snapshots = new ActiveStreamSnapshots(clock, _ -> {});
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

  // The snapshots of the others expire during an outage, so their silence proves nothing.
  @Test
  @DisplayName(
      "Should not say that the stream ended when NATS is not connected and no server instance is"
          + " known to play it")
  void shouldNotSayThatTheStreamEndedWhenNatsIsNotConnectedAndNoServerInstanceIsKnownToPlayIt() {
    losingNats();
    var unknown = UUID.randomUUID();

    assertThatThrownBy(() -> service.administrativelyEndPlaybackSession(serverAdmin, unknown))
        .isInstanceOf(ServerInstanceUnreachableException.class);
  }

  // During a network partition, two server instances can play the same playback session (ADR 0119).
  @Test
  @DisplayName(
      "Should not say that the stream ended when NATS is not connected and another server instance"
          + " plays it too")
  void shouldNotSayThatTheStreamEndedWhenNatsIsNotConnectedAndAnotherInstancePlaysItToo() {
    losingNats();
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));
    var onBoth = playing.playbackSessionId();
    snapshots.keep(UUID.randomUUID(), List.of(streamElsewhere(onBoth)));
    // The snapshot expires while this server instance still cleans up.
    streams.beforeNextEnd(() -> clock.advance(Duration.ofMinutes(1)));

    assertThatThrownBy(() -> service.administrativelyEndPlaybackSession(serverAdmin, onBoth))
        .isInstanceOf(ServerInstanceUnreachableException.class);

    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should succeed each time when the stream plays only here and NATS is not connected")
  void shouldSucceedEachTimeWhenTheStreamPlaysOnlyHereAndNatsIsNotConnected() {
    losingNats();
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));
    var here = playing.playbackSessionId();

    service.administrativelyEndPlaybackSession(serverAdmin, here);

    assertThat(streams.getAllSessions()).isEmpty();
    assertThatCode(() -> service.administrativelyEndPlaybackSession(serverAdmin, here))
        .doesNotThrowAnyException();
  }

  // The viewer's client closes the playback session as soon as it reads the reason.
  @Test
  @DisplayName(
      "Should succeed when the viewer closes the playback session during the end and NATS is not"
          + " connected")
  void shouldSucceedWhenTheViewerClosesThePlaybackSessionDuringTheEndAndNatsIsNotConnected() {
    losingNats();
    var playing = acceptedPlayback(playbackSessions.start(viewersStart));
    var here = playing.playbackSessionId();
    streams.beforeNextEnd(() -> playbackSessions.close(playbackRequest(playing, viewersStart)));

    assertThatCode(() -> service.administrativelyEndPlaybackSession(serverAdmin, here))
        .doesNotThrowAnyException();

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playbackSessions.holds(here)).isFalse();
  }

  @Test
  @DisplayName("Should name the missing argument when the caller or the ID is null")
  void shouldNameTheMissingArgumentWhenTheCallerOrTheIdIsNull() {
    var id = UUID.randomUUID();

    assertThatNullPointerException()
        .isThrownBy(() -> service.administrativelyEndPlaybackSession(null, id))
        .withMessageContaining("identity");
    assertThatNullPointerException()
        .isThrownBy(() -> service.administrativelyEndPlaybackSession(serverAdmin, null))
        .withMessageContaining("playbackSessionId");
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
