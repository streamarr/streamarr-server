package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.netflix.graphql.dgs.DgsDataLoader;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.auth.ChangedManagerInvitation;
import com.streamarr.server.domain.auth.ManagerInvitationAction;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.ProfileManagerInvitationsFilter;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dataloaders.ManagerInvitationNamesDataLoader;
import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.ManagerInvitationAudience;
import com.streamarr.server.graphql.subscriptions.ProfileManagersEventListener;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.graphql.subscriptions.SubscriptionPayloads;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import com.streamarr.server.services.identity.ManagerInvitationNames;
import com.streamarr.server.services.identity.ManagerInvitationParties;
import com.streamarr.server.services.identity.ManagerInvitationPartiesService;
import com.streamarr.server.services.identity.ManagerListChangesService;
import com.streamarr.server.services.identity.ProfileManagerInvitationsList;
import com.streamarr.server.services.identity.ProfileManagersList;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.dataloader.MappedBatchLoader;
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

/**
 * What one delivery of a change reads, and that a change the server could not read arrives as null
 * with an error.
 */
@Tag("UnitTest")
@DisplayName("Profile Managers Subscription Resolver Tests")
@EnableDgsTest
@SpringBootTest(
    classes = {
      ProfileManagersSubscriptionResolver.class,
      ProfileManagersEventListener.class,
      ManagerInvitationPartiesResolver.class,
      ManagerInvitationPartiesService.class,
      ProfileManagersSubscriptionResolverTest.LaterNames.class,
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
  private static final Duration LIFETIME = Duration.ofDays(1);
  private static final int OPERATION_BUFFER = 4;

  @Autowired private DgsQueryExecutor queries;
  @Autowired private FakeProfileRepository profiles;
  @Autowired private UnreadableInvitations invitations;
  @Autowired private UnreadableAccounts accounts;
  @Autowired private FakeAuthorizationService authorization;
  @Autowired private MutableClock clock;
  @Autowired private ProfileManagersEventListener changes;

  private Profile alex;

  @BeforeEach
  void saveTheProfile() {
    authorization.allowAll();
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

    invitations.failNextRead();
    changes.onManagerInvitationChanged(issued(waiting));
    changes.onManagerInvitationChanged(issued(waiting));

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
    changes.onProfileManagerChanged(change);
    changes.onProfileManagerChanged(change);

    assertThat(received).hasSize(2);
    assertUnread(received.getFirst(), "profileManagerChanged");
    assertThat(received.getLast().getErrors()).isEmpty();
    assertThat(read(received.getLast(), "data.profileManagerChanged.placement.nodeId"))
        .isEqualTo(change.accountId().toString());
  }

  @Test
  @DisplayName("Should deliver the names it read with the decision when no later read may be made")
  void shouldDeliverTheNamesItReadWithTheDecisionWhenNoLaterReadMayBeMade() {
    var waiting = invitations.save(waitingInvitation());
    alex.setName("Alexandra");
    profiles.save(alex);
    var received =
        received(
            """
            subscription { managerInvitationChanged(profileId: "%s") { placement {
              ... on ManagerInvitationEdge { node { profileName inviterDisplayName } } } } }
            """);

    changes.onManagerInvitationChanged(issued(waiting));

    assertThat(received)
        .singleElement()
        .satisfies(delivery -> {
          assertThat(delivery.getErrors()).isEmpty();
          assertThat(read(delivery, "data.managerInvitationChanged.placement.node.profileName"))
              .isEqualTo("Alexandra");
          assertThat(
                  read(delivery, "data.managerInvitationChanged.placement.node.inviterDisplayName"))
              .isEqualTo("Noah");
        });
  }

  @Test
  @DisplayName("Should deliver a waiting invitation when it expires just after it was read")
  void shouldDeliverAWaitingInvitationWhenItExpiresJustAfterItWasRead() {
    var waiting = invitations.save(waitingInvitation());
    var received =
        received(
            """
            subscription { managerInvitationChanged(profileId: "%s") { placement {
              ... on ManagerInvitationEdge { node { status } } } } }
            """);

    invitations.afterNextRead(() -> clock.advance(LIFETIME));
    changes.onManagerInvitationChanged(issued(waiting));

    assertThat(received)
        .singleElement()
        .extracting(
            delivery -> read(delivery, "data.managerInvitationChanged.placement.node.status"))
        .isEqualTo("PENDING");
  }

  @Test
  @DisplayName(
      "Should keep a manager's operation open when more changes than it can hold concern only"
          + " ServerAdmins")
  void shouldKeepAManagersOperationOpenWhenMoreChangesThanItCanHoldConcernOnlyServerAdmins() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.ViewHouseholds
            ? new Decision.Denied<>(Decision.DenialReason.POLICY)
            : new Decision.Allowed<>(AuthorizationUnit.INSTANCE));
    var waiting = invitations.save(waitingInvitation());
    var stalled = new RecordingSubscriber<ExecutionResult>(0);
    open("""
    subscription { managerInvitationChanged(profileId: "%s") { placement {
      ... on ManagerInvitationEdge { node { id } } } } }
    """)
        .subscribe(stalled);
    var invalidatedForItsAccount =
        changed(waiting, new ManagerInvitationAction.InvalidatedForItsAccount());

    for (var change = 0; change <= OPERATION_BUFFER; change++) {
      changes.onManagerInvitationChanged(invalidatedForItsAccount);
    }

    changes.onManagerInvitationChanged(issued(waiting));
    stalled.request(1);
    assertThat(read(stalled.take(), "data.managerInvitationChanged.placement.node.id"))
        .isEqualTo(waiting.getId().toString());
  }

  private static ProfileManagerInvitationChangedEvent issued(ProfileManagerInvitation invitation) {
    return changed(invitation, new ManagerInvitationAction.Issued());
  }

  private static ProfileManagerInvitationChangedEvent changed(
      ProfileManagerInvitation invitation, ManagerInvitationAction action) {
    return new ProfileManagerInvitationChangedEvent(
        ChangedManagerInvitation.of(invitation), action, NOW);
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
    var received = new CopyOnWriteArrayList<ExecutionResult>();
    Flux.from(open(subscription)).subscribe(received::add);
    return received;
  }

  private Publisher<ExecutionResult> open(String subscription) {
    var opened = queries.execute(subscription.formatted(alex.getId()));
    assertThat(opened.getErrors()).isEmpty();
    return opened.getData();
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
            .expiresAt(clock.instant().plus(LIFETIME))
            .publicId(UUID.randomUUID().toString())
            .secretDigest(new byte[] {1})
            .build();
    AuditFieldSetter.setCreatedOn(invitation, NOW);
    return invitation;
  }

  /** Names read later than the change: by then the reader may have lost the list. */
  @DgsDataLoader(name = ManagerInvitationNamesDataLoader.NAME)
  static final class LaterNames
      implements MappedBatchLoader<ManagerInvitationParties, ManagerInvitationNames> {

    @Override
    public CompletionStage<Map<ManagerInvitationParties, ManagerInvitationNames>> load(
        Set<ManagerInvitationParties> invitations) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("The names were read after the decision."));
    }
  }

  static final class UnreadableInvitations extends FakeProfileManagerInvitationRepository {

    private boolean failing;
    private Runnable afterRead = () -> {};

    void failNextRead() {
      failing = true;
    }

    void afterNextRead(Runnable what) {
      afterRead = what;
    }

    @Override
    public Optional<Row<ProfileManagerInvitation>> findRowPendingForProfile(
        ProfileManagerInvitationsFilter filter, Instant now, UUID invitationId) {
      if (failing) {
        failing = false;
        throw new IllegalStateException("no database connection");
      }

      var row = super.findRowPendingForProfile(filter, now, invitationId);
      afterRead.run();
      afterRead = () -> {};
      return row;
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
    MutableClock clock() {
      return new MutableClock(new AtomicReference<>(NOW));
    }

    @Bean
    KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managerChanges() {
      return broadcaster("profileManagerChanged");
    }

    @Bean
    KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
        invitationChanges() {
      return broadcaster("managerInvitationChanged");
    }

    private static <K, T> KeyedSubscriptionBroadcaster<K, T> broadcaster(String field) {
      return KeyedSubscriptionBroadcaster.<K, T>builder()
          .field(field)
          .meterRegistry(new SimpleMeterRegistry())
          .deliveryScheduler(Schedulers.immediate())
          .operationBuffer(OPERATION_BUFFER)
          .build();
    }
  }
}
