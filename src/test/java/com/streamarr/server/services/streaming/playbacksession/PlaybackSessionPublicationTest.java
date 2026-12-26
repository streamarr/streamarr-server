package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Publication Tests")
class PlaybackSessionPublicationTest {

  private static final Duration RETENTION = Duration.ofHours(24);

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakePlaybackAuthorityGate authority = new FakePlaybackAuthorityGate();
  private final MutableClock clock = new MutableClock();
  private final PlaybackSessionService service =
      PlaybackSessionService.builder()
          .eventPublisher(_ -> {})
          .streamingService(streams)
          .authorityGate(authority)
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(clock)
          .build();

  @Test
  @DisplayName("Should read an open playback session with its owner when it is held here")
  void shouldReadAnOpenPlaybackSessionWithItsOwnerWhenItIsHeldHere() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(service.start(command));

    var held = service.held(started.playbackSessionId());

    assertThat(held)
        .contains(new HeldPlaybackSession(command.identity().playbackAuthority(), started));
  }

  @Test
  @DisplayName("Should read nothing when the playback session ended or was never held here")
  void shouldReadNothingWhenThePlaybackSessionEndedOrWasNeverHeldHere() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(service.start(command));

    service.close(playbackRequest(started, command));

    assertThat(service.held(started.playbackSessionId())).isEmpty();
    assertThat(service.held(UUID.randomUUID())).isEmpty();
  }

  @Test
  @DisplayName("Should leave the viewer's last access alone when it reads a held playback session")
  void shouldLeaveTheViewersLastAccessAloneWhenItReadsAHeldPlaybackSession() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(service.start(command));
    streams.getAllSessions().iterator().next().setLastAccessedAt(clock.instant());

    clock.advance(Duration.ofHours(23));
    assertThat(service.held(started.playbackSessionId())).isPresent();
    clock.advance(Duration.ofHours(2));
    service.reapExpired(clock.instant(), RETENTION);

    assertThat(service.held(started.playbackSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should keep a published change when its owner observes it")
  void shouldKeepAPublishedChangeWhenItsOwnerObservesIt() {
    var owner = ownerAuthority();
    var change = publishedChangeOwnedBy(owner);

    var observed = service.observePublished(requestBy(owner, change), change);

    assertThat(observed).contains(change);
  }

  @ParameterizedTest
  @MethodSource("otherCallers")
  @DisplayName("Should keep a published change from a caller when the caller does not own it")
  void shouldKeepAPublishedChangeFromACallerWhenTheCallerDoesNotOwnIt(
      UnaryOperator<PlaybackAuthority.PlaybackAuthorityBuilder> otherCaller) {
    var owner = ownerAuthority();
    var change = publishedChangeOwnedBy(owner);
    var caller = otherCaller.apply(copyOf(owner)).build();

    var observed = service.observePublished(requestBy(caller, change), change);

    assertThat(observed).isEmpty();
  }

  static Stream<Named<UnaryOperator<PlaybackAuthority.PlaybackAuthorityBuilder>>> otherCallers() {
    return Stream.of(
        Named.of(
            "another sign-in of the same Profile",
            caller -> caller.authSessionId(UUID.randomUUID())),
        Named.of("another Profile", caller -> caller.profileId(UUID.randomUUID())),
        Named.of("another Household", caller -> caller.householdId(UUID.randomUUID())),
        Named.of("another Account", caller -> caller.accountId(UUID.randomUUID())));
  }

  @Test
  @DisplayName("Should refuse the owner when live authority no longer lets the owner play")
  void shouldRefuseTheOwnerWhenLiveAuthorityNoLongerLetsTheOwnerPlay() {
    var owner = ownerAuthority();
    var change = publishedChangeOwnedBy(owner);
    var request = requestBy(owner, change);
    authority.deny();

    assertThatThrownBy(() -> service.observePublished(request, change))
        .isInstanceOf(AuthenticationRequiredException.class);
  }

  private static PlaybackAuthority.PlaybackAuthorityBuilder copyOf(PlaybackAuthority owner) {
    return PlaybackAuthority.builder()
        .authSessionId(owner.authSessionId())
        .accountId(owner.accountId())
        .householdId(owner.householdId())
        .profileId(owner.profileId());
  }

  private static PlaybackAuthority ownerAuthority() {
    return defaultPlaybackAuthorityBuilder().build();
  }

  // Another server instance holds the playback session, so this one has no record of it.
  private static PlaybackSessionChange publishedChangeOwnedBy(PlaybackAuthority owner) {
    var elsewhere = playbackServiceBuilder(new FakeCreatingStreamingService()).build();
    var started =
        acceptedPlayback(
            elsewhere.start(startPlaybackBuilder().identity(identityFor(owner)).build()));
    return PlaybackSessionChange.builder()
        .owner(owner)
        .details(
            PlaybackSessionDetails.of(
                started, (_, _) -> "signed decisions", _ -> UploadBudgetUse.BUDGET_OFF))
        .replacementSubtitleTracks(List.of())
        .build();
  }

  private static PlaybackSessionRequest requestBy(
      PlaybackAuthority caller, PlaybackSessionChange change) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(change.details().id())
        .identity(identityFor(caller))
        .build();
  }
}
