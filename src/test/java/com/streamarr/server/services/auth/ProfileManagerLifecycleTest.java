package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeProfileManagerRepository;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Profile Manager Lifecycle Tests")
class ProfileManagerLifecycleTest {

  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID PROFILE = UUID.randomUUID();

  private final FakeProfileManagerRepository managers = new FakeProfileManagerRepository();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ProfileManagerLifecycle lifecycle = new ProfileManagerLifecycle(managers, events);

  @Test
  @DisplayName("Should announce the manager once when the same grant is given twice")
  void shouldAnnounceTheManagerOnceWhenTheSameGrantIsGivenTwice() {
    assertThat(lifecycle.tryGrantDirectManagement(ACCOUNT, PROFILE)).isTrue();
    assertThat(lifecycle.tryGrantDirectManagement(ACCOUNT, PROFILE)).isFalse();

    assertThat(managers.existsByAccountIdAndProfileId(ACCOUNT, PROFILE)).isTrue();
    assertThat(announced()).containsExactly(new ProfileManagerChangedEvent(PROFILE, ACCOUNT));
  }

  @Test
  @DisplayName("Should announce the manager once when the same grant is taken twice")
  void shouldAnnounceTheManagerOnceWhenTheSameGrantIsTakenTwice() {
    managers.tryGrantDirectManagement(ACCOUNT, PROFILE);

    assertThat(lifecycle.tryRevokeDirectManagement(ACCOUNT, PROFILE)).isTrue();
    assertThat(lifecycle.tryRevokeDirectManagement(ACCOUNT, PROFILE)).isFalse();

    assertThat(managers.existsByAccountIdAndProfileId(ACCOUNT, PROFILE)).isFalse();
    assertThat(announced()).containsExactly(new ProfileManagerChangedEvent(PROFILE, ACCOUNT));
  }

  @Test
  @DisplayName("Should announce every Profile that the Account manages when the Account is deleted")
  void shouldAnnounceEveryProfileThatTheAccountManagesWhenTheAccountIsDeleted() {
    var secondProfile = UUID.randomUUID();
    managers.tryGrantDirectManagement(ACCOUNT, PROFILE);
    managers.tryGrantDirectManagement(ACCOUNT, secondProfile);
    managers.tryGrantDirectManagement(UUID.randomUUID(), PROFILE);

    lifecycle.announceDeletionWithAccount(ACCOUNT);

    assertThat(announced())
        .containsExactlyInAnyOrder(
            new ProfileManagerChangedEvent(PROFILE, ACCOUNT),
            new ProfileManagerChangedEvent(secondProfile, ACCOUNT));
  }

  private List<ProfileManagerChangedEvent> announced() {
    return events.getEventsOfType(ProfileManagerChangedEvent.class);
  }
}
