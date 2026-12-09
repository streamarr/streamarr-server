package com.streamarr.server.services.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.PlaybackAuthorityDecision;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Playback Authorization Service Tests")
class PlaybackAuthorizationServiceTest {

  private final AuthenticatedIdentity identity =
      AuthenticatedIdentityFixture.profileScopedBuilder().build();
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(identity);
  private final PlaybackAuthorizationService service =
      new PlaybackAuthorizationService(authorization);

  @Test
  @DisplayName("Should allow playback when the authority matches and Cedar allows")
  void shouldAllowPlaybackWhenAuthorityMatchesAndCedarAllows() {
    var authority = identity.playbackAuthority();

    assertThat(service.decide(identity, authority)).isEqualTo(PlaybackAuthorityDecision.ALLOWED);
    assertThat(authorization.recordedIntents()).containsExactly(new Intent.Playback());
  }

  @Test
  @DisplayName("Should deny playback when the stream's authority is not this request's identity")
  void shouldDenyPlaybackWhenStreamAuthorityIsNotThisRequestsIdentity() {
    var own = identity.playbackAuthority();
    var other =
        PlaybackAuthority.builder()
            .authSessionId(own.authSessionId())
            .accountId(own.accountId())
            .householdId(own.householdId())
            .profileId(UUID.randomUUID())
            .build();

    assertThat(service.decide(identity, other)).isEqualTo(PlaybackAuthorityDecision.DENIED);
    assertThat(authorization.recordedIntents()).isEmpty();
  }

  @Test
  @DisplayName("Should deny playback when the request identity has no selected Profile")
  void shouldDenyPlaybackWhenRequestIdentityHasNoSelectedProfile() {
    var accountIdentity = AuthenticatedIdentityFixture.accountScopedBuilder().build();
    var accountAuthorization = new FakeAuthorizationService(accountIdentity);
    var accountScoped = new PlaybackAuthorizationService(accountAuthorization);
    var authority = identity.playbackAuthority();

    assertThat(accountScoped.decide(accountIdentity, authority))
        .isEqualTo(PlaybackAuthorityDecision.DENIED);
    assertThat(accountAuthorization.recordedIntents()).isEmpty();
  }

  @Test
  @DisplayName("Should deny playback when Cedar denies")
  void shouldDenyPlaybackWhenCedarDenies() {
    var authority = identity.playbackAuthority();
    authorization.denyAll();

    assertThat(service.decide(identity, authority)).isEqualTo(PlaybackAuthorityDecision.DENIED);
  }

  @ParameterizedTest
  @EnumSource(Decision.FailureCause.class)
  @DisplayName("Should answer unavailable rather than deny when Cedar cannot decide")
  void shouldAnswerUnavailableRatherThanDenyWhenCedarCannotDecide(Decision.FailureCause cause) {
    var authority = identity.playbackAuthority();
    authorization.failWith(cause);

    assertThat(service.decide(identity, authority))
        .isEqualTo(PlaybackAuthorityDecision.UNAVAILABLE);
  }
}
