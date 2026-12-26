package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.dto.ActiveStreamDto;
import com.streamarr.server.graphql.dto.EndedActiveStreamDto;
import com.streamarr.server.graphql.subscriptions.ActiveStreamBroadcaster;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamAdministrationService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshots;
import com.streamarr.server.services.streaming.activestream.PlaybackSessionEndBridge;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.convention.TestBean;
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
  @TestBean private ActiveStreamAdministrationService administration;
  @TestBean private ActiveStreamBroadcaster broadcaster;
  @TestBean private TitleVisibilityService titleVisibility;

  @Autowired private DgsQueryExecutor graphQl;

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static ActiveStreamAdministrationService administration() {
    return new ActiveStreamAdministrationService(
        AUTHORIZATION,
        playbackServiceBuilder(new FakeCreatingStreamingService()).build(),
        new ActiveStreamSnapshots(new MutableClock(), _ -> {}),
        new StaticListableBeanFactory().getBeanProvider(PlaybackSessionEndBridge.class));
  }

  static ActiveStreamService activeStreams() {
    return ActiveStreamService.builder().authorizationService(AUTHORIZATION).build();
  }

  static TitleVisibilityService titleVisibility() {
    return everyTitleVisible();
  }

  static ActiveStreamBroadcaster broadcaster() {
    var settings =
        Map.of(
            "graphql.subscriptions.operation-buffer", "2",
            "graphql.subscriptions.max-operations-per-connection", "10",
            "graphql.subscriptions.connection-send-buffer", "64KB",
            "graphql.subscriptions.delivery-fetch-timeout", "5s");
    return new ActiveStreamBroadcaster(
        new SimpleMeterRegistry(),
        Schedulers.immediate(),
        new Binder(new MapConfigurationPropertySource(settings))
            .bindOrCreate("graphql.subscriptions", SubscriptionProperties.class));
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
    var failed = delivered.take();
    assertThat(changeIn(failed)).isNull();
    assertThat(failed.getErrors())
        .singleElement()
        .satisfies(error ->
            assertThat(error.getPath()).containsExactly("activeStreamsChanged", "profile"));

    broadcaster.getChanges().broadcast(readable);
    assertThat(changeIn(delivered.take()))
        .isEqualTo(
            Map.of(
                "__typename", "ActiveStream",
                "playbackSessionId", "playing",
                "profile", Map.of("id", "viewer")));

    broadcaster.getChanges().broadcast(new EndedActiveStreamDto("playing"));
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
