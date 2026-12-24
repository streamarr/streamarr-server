package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.dto.ActiveStreamDto;
import com.streamarr.server.graphql.dto.EndedActiveStreamDto;
import com.streamarr.server.graphql.subscriptions.ActiveStreamBroadcaster;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.util.unit.DataSize;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(classes = {ActiveStreamResolver.class, StreamarrDataFetcherExceptionHandler.class})
@DisplayName("Active Stream Change Resolver Tests")
class ActiveStreamChangeResolverTest {

  private static final FakeAuthorizationService AUTHORIZATION =
      new FakeAuthorizationService(profileScopedBuilder().build()).allowAll();

  @TestBean private AuthorizationService authorization;
  @TestBean private ActiveStreamService activeStreams;
  @TestBean private ActiveStreamBroadcaster broadcaster;

  @Autowired private DgsQueryExecutor graphQl;

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static ActiveStreamService activeStreams() {
    return ActiveStreamService.builder().authorizationService(AUTHORIZATION).build();
  }

  static ActiveStreamBroadcaster broadcaster() {
    return new ActiveStreamBroadcaster(
        new SimpleMeterRegistry(),
        Schedulers.immediate(),
        new SubscriptionProperties(64, 32, DataSize.ofMegabytes(1), Duration.ofSeconds(10)));
  }

  @Test
  @DisplayName(
      "Should send null with an error, then the next changes, when a stream's required field"
          + " cannot be read")
  void shouldSendNullWithAnErrorThenTheNextChangesWhenAStreamsRequiredFieldCannotBeRead() {
    var delivered = subscribe();
    var readable =
        ActiveStreamDto.builder()
            .playbackSessionId("playing")
            .profile(new ActiveStreamDto.ProfileDto("viewer", "Viewer"))
            .build();
    var withoutProfile = ActiveStreamDto.builder().playbackSessionId("unreadable").build();

    broadcaster.getChanges().broadcast(withoutProfile);
    broadcaster.getChanges().broadcast(readable);
    broadcaster.getChanges().broadcast(new EndedActiveStreamDto("playing"));

    var failed = delivered.take();
    assertThat(changeIn(failed)).isNull();
    assertThat(failed.getErrors())
        .singleElement()
        .satisfies(error ->
            assertThat(error.getPath()).containsExactly("activeStreamsChanged", "profile"));
    assertThat(changeIn(delivered.take()))
        .isEqualTo(
            Map.of(
                "__typename", "ActiveStream",
                "playbackSessionId", "playing",
                "profile", Map.of("id", "viewer")));
    assertThat(changeIn(delivered.take()))
        .isEqualTo(Map.of("__typename", "EndedActiveStream", "playbackSessionId", "playing"));
  }

  private RecordingSubscriber<ExecutionResult> subscribe() {
    var opened =
        graphQl.execute(
            """
            subscription {
              activeStreamsChanged {
                __typename
                ... on ActiveStream { playbackSessionId profile { id } }
                ... on EndedActiveStream { playbackSessionId }
              }
            }
            """);
    assertThat(opened.getErrors()).isEmpty();
    var delivered = new RecordingSubscriber<ExecutionResult>(Long.MAX_VALUE);
    opened.<Publisher<ExecutionResult>>getData().subscribe(delivered);
    return delivered;
  }

  private static Map<String, Object> changeIn(ExecutionResult result) {
    return result.<Map<String, Map<String, Object>>>getData().get("activeStreamsChanged");
  }
}
