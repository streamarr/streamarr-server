package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.ProfileHouseholdShareFixture.activeShareBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.fakes.FakeAuthorizationDecider;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.subscriptions.SubscriptionBroadcaster;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.events.ProfileShareChangedEvent;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.services.identity.ProfileSharingService;
import com.streamarr.server.services.identity.ShareChange;
import com.streamarr.server.support.security.WithAccountContext;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@EnableDgsTest
@WithAccountContext
@SpringBootTest(
    classes = {
      ProfileShareSubscriptionResolver.class,
      ProfileSharePlacementResolverTest.Broadcasting.class,
      PositionCursorCodec.class,
      RelayConnectionAdapter.class,
      JacksonAutoConfiguration.class,
      SecurityContextAuthorizationService.class,
      FakeAuthorizationDecider.class
    })
@Tag("UnitTest")
@DisplayName("Profile Share Placement Resolver Tests")
class ProfileSharePlacementResolverTest {

  @Autowired private DgsQueryExecutor dgsQueryExecutor;
  @Autowired private SubscriptionBroadcaster<ProfileShareChangedEvent> broadcaster;
  @MockitoBean private ProfileSharingService profileSharingService;
  @MockitoBean private UserAccountRepository userAccountRepository;

  @Test
  @DisplayName("Should send null with an error when one list cannot be read")
  void shouldSendNullWithAnErrorWhenOneListCannotBeRead() {
    var share = storedShare();
    when(profileSharingService.shareChange(any(), any()))
        .thenReturn(Optional.of(new ShareChange(share.getId(), Optional.of(share))));
    when(profileSharingService.householdShareRow(any(), any(), eq(share.getId())))
        .thenThrow(new QueryTimeoutException("Timed out"));

    var delivered = deliveredChange(share);

    assertThat(delivered.getErrors())
        .singleElement()
        .satisfies(error ->
            assertThat(error.getPath())
                .containsExactly("profileShareChanged", "householdSharesPlacement"));
    var change = changeIn(delivered);
    assertThat(change).containsEntry("householdSharesPlacement", null);
    // The list that could be read does not hold the share, and says so.
    assertThat(change)
        .containsEntry(
            "profileSharesPlacement",
            Map.of("__typename", "RemovedFromList", "nodeId", share.getId().toString()));
  }

  @Test
  @DisplayName("Should name a deleted share when it is gone before its change is delivered")
  void shouldNameADeletedShareWhenItIsGoneBeforeItsChangeIsDelivered() {
    var share = storedShare();
    var id = share.getId().toString();
    when(profileSharingService.shareChange(any(), any()))
        .thenReturn(Optional.of(new ShareChange(share.getId(), Optional.empty())));

    var delivered = deliveredChange(share);

    assertThat(delivered.getErrors()).isEmpty();
    var gone = Map.of("__typename", "RemovedFromList", "nodeId", id);
    assertThat(changeIn(delivered))
        .containsEntry("share", Map.of("__typename", "RemovedProfileShare", "shareId", id))
        .containsEntry("householdSharesPlacement", gone)
        .containsEntry("profileSharesPlacement", gone);
  }

  private static ProfileHouseholdShare storedShare() {
    return activeShareBuilder()
        .id(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .householdId(UUID.randomUUID())
        .build();
  }

  private ExecutionResult deliveredChange(ProfileHouseholdShare share) {
    var opened =
        dgsQueryExecutor.execute(
            """
            subscription {
              profileShareChanged {
                share {
                  __typename
                  ... on ProfileShare { id }
                  ... on RemovedProfileShare { shareId }
                }
                householdSharesPlacement { ...placement }
                profileSharesPlacement { ...placement }
              }
            }
            fragment placement on ProfileSharePlacement {
              __typename
              ... on ProfileShareEdge { cursor }
              ... on RemovedFromList { nodeId }
            }
            """);
    assertThat(opened.getErrors()).isEmpty();
    Publisher<ExecutionResult> changes = opened.getData();
    var next = Flux.from(changes).next().toFuture();
    broadcaster.broadcast(new ProfileShareChangedEvent(ChangedShare.of(share), true));
    return next.orTimeout(5, TimeUnit.SECONDS).join();
  }

  private static Map<String, Object> changeIn(ExecutionResult delivered) {
    return delivered.<Map<String, Map<String, Object>>>getData().get("profileShareChanged");
  }

  static class Broadcasting {

    @Bean
    SubscriptionBroadcaster<ProfileShareChangedEvent> profileShareChangeBroadcaster() {
      return SubscriptionBroadcaster.<ProfileShareChangedEvent>builder()
          .field("profileShareChanged")
          .meterRegistry(new SimpleMeterRegistry())
          .deliveryScheduler(Schedulers.immediate())
          .operationBuffer(8)
          .build();
    }

    @Bean
    Clock clock() {
      return Clock.systemUTC();
    }
  }
}
