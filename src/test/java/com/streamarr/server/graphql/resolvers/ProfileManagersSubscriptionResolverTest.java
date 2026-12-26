package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.ProfileManagerInvitationsFilter;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.SubscriptionPayloads;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.identity.ManagerListChangesService;
import com.streamarr.server.services.identity.ProfileManagerInvitationsList;
import com.streamarr.server.services.identity.ProfileManagersList;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/** A change that the server could not read arrives as null with an error, and the next one does. */
@Tag("UnitTest")
@DisplayName("Profile Managers Subscription Resolver Tests")
@EnableDgsTest
@SpringBootTest(
    classes = {
      ProfileManagersSubscriptionResolver.class,
      ManagerListChangesService.class,
      ProfileManagersList.class,
      ProfileManagerInvitationsList.class,
      PositionCursorCodec.class,
      RelayConnectionAdapter.class,
      SubscriptionPayloads.class,
      StreamarrDataFetcherExceptionHandler.class,
      ProfileManagersSubscriptionResolverTest.TestConfig.class
    })
class ProfileManagersSubscriptionResolverTest {

  private static final Instant NOW = Instant.parse("2026-12-26T12:00:00Z");

  @Autowired private DgsQueryExecutor queries;
  @Autowired private FakeProfileRepository profiles;
  @Autowired private UnreadableInvitations invitations;
  @Autowired private UnreadableAccounts accounts;

  @Autowired private KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managerChanges;

  @Autowired private KeyedSubscriptionBroadcaster<UUID, WaitingInvitationChange> invitationChanges;

  private Profile alex;

  @BeforeEach
  void saveTheProfile() {
    alex =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(UUID.randomUUID()).build());
  }

  @Test
  @DisplayName(
      "Should deliver null with an error, then the next change, when an invitation cannot be read")
  void shouldDeliverNullWithAnErrorThenTheNextChangeWhenAnInvitationCannotBeRead() {
    var waiting = invitations.save(waitingInvitation());
    var received =
        received(
            """
            subscription { managerInvitationChanged(profileId: "%s") { placement {
              ... on ManagerInvitationEdge { node { id } } ... on RemovedFromList { nodeId } } } }
            """);
    var change =
        new WaitingInvitationChange(
            alex.getId(), waiting.getId(), Readers.MANAGERS_AND_SERVER_ADMINS);

    invitations.failNextRead();
    invitationChanges.broadcast(alex.getId(), change);
    invitationChanges.broadcast(alex.getId(), change);

    assertThat(received).hasSize(2);
    assertUnread(received.getFirst(), "managerInvitationChanged");
    assertThat(received.getLast().getErrors()).isEmpty();
    assertThat(read(received.getLast(), "data.managerInvitationChanged.placement.node.id"))
        .isEqualTo(waiting.getId().toString());
  }

  @Test
  @DisplayName(
      "Should deliver null with an error, then the next change, when a manager cannot be read")
  void shouldDeliverNullWithAnErrorThenTheNextChangeWhenAManagerCannotBeRead() {
    var received =
        received(
            """
            subscription { profileManagerChanged(profileId: "%s") { placement {
              ... on ProfileManagerEdge { cursor } ... on RemovedFromList { nodeId } } } }
            """);
    var change = new ProfileManagerChangedEvent(alex.getId(), UUID.randomUUID());

    accounts.failNextRead();
    managerChanges.broadcast(alex.getId(), change);
    managerChanges.broadcast(alex.getId(), change);

    assertThat(received).hasSize(2);
    assertUnread(received.getFirst(), "profileManagerChanged");
    assertThat(received.getLast().getErrors()).isEmpty();
    assertThat(read(received.getLast(), "data.profileManagerChanged.placement.nodeId"))
        .isEqualTo(change.accountId().toString());
  }

  private static void assertUnread(ExecutionResult delivery, String field) {
    assertThat(read(delivery, "data." + field)).isNull();
    assertThat(delivery.getErrors())
        .singleElement()
        .satisfies(error -> {
          assertThat(error.getPath()).containsExactly(field);
          assertThat(error.getMessage()).doesNotContain("connection");
        });
  }

  private static Object read(ExecutionResult delivery, String path) {
    return JsonPath.read(delivery.toSpecification(), path);
  }

  private List<ExecutionResult> received(String subscription) {
    var opened = queries.execute(subscription.formatted(alex.getId()));
    assertThat(opened.getErrors()).isEmpty();
    var received = new CopyOnWriteArrayList<ExecutionResult>();
    Flux.from(opened.<Publisher<ExecutionResult>>getData()).subscribe(received::add);
    return received;
  }

  private ProfileManagerInvitation waitingInvitation() {
    var invitation =
        ProfileManagerInvitation.builder()
            .profileId(alex.getId())
            .profileName(alex.getName())
            .inviterAccountId(UUID.randomUUID())
            .inviterDisplayName("Noah")
            .recipientEmail("kit@example.com")
            .status(ProfileManagerInvitationStatus.PENDING)
            .expiresAt(NOW.plus(Duration.ofDays(1)))
            .publicId(UUID.randomUUID().toString())
            .secretDigest(new byte[] {1})
            .build();
    AuditFieldSetter.setCreatedOn(invitation, NOW);
    return invitation;
  }

  static final class UnreadableInvitations extends FakeProfileManagerInvitationRepository {

    private boolean failing;

    void failNextRead() {
      failing = true;
    }

    @Override
    public Optional<Row<ProfileManagerInvitation>> findRowPendingForProfile(
        ProfileManagerInvitationsFilter filter, Instant now, UUID invitationId) {
      if (failing) {
        failing = false;
        throw new IllegalStateException("no database connection");
      }

      return super.findRowPendingForProfile(filter, now, invitationId);
    }
  }

  /** Accounts of which none manages a Profile. */
  static final class UnreadableAccounts extends FakeUserAccountRepository {

    private boolean failing;

    void failNextRead() {
      failing = true;
    }

    @Override
    public Optional<Row<UserAccount>> findRowManaging(UUID profileId, UUID accountId) {
      if (failing) {
        failing = false;
        throw new IllegalStateException("no database connection");
      }

      return Optional.empty();
    }
  }

  @TestConfiguration
  static class TestConfig {

    @Bean
    FakeAuthorizationService authorizationService() {
      return new FakeAuthorizationService(
          AuthenticatedIdentityFixture.accountScopedBuilder().build());
    }

    @Bean
    FakeProfileRepository profileRepository() {
      return new FakeProfileRepository();
    }

    @Bean
    UnreadableInvitations invitationRepository() {
      return new UnreadableInvitations();
    }

    @Bean
    UnreadableAccounts userAccountRepository() {
      return new UnreadableAccounts();
    }

    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }

    @Bean
    Clock clock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    @Bean
    KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managerChanges() {
      return broadcaster("profileManagerChanged");
    }

    @Bean
    KeyedSubscriptionBroadcaster<UUID, WaitingInvitationChange> invitationChanges() {
      return broadcaster("managerInvitationChanged");
    }

    private static <T> KeyedSubscriptionBroadcaster<UUID, T> broadcaster(String field) {
      return KeyedSubscriptionBroadcaster.<UUID, T>builder()
          .field(field)
          .meterRegistry(new SimpleMeterRegistry())
          .deliveryScheduler(Schedulers.immediate())
          .operationBuffer(4)
          .build();
    }
  }
}
