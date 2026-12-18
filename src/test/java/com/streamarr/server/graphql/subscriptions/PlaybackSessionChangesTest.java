package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionBroadcasterFixture.changesThrough;
import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeCreatingStreamingService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@Tag("UnitTest")
@DisplayName("Playback Session Changes Tests")
class PlaybackSessionChangesTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();

  @Test
  @DisplayName(
      "Should hand a change here to its owner's operation when reading the change to publish"
          + " through NATS fails")
  void shouldHandAChangeHereToItsOwnersOperationWhenReadingTheChangeToPublishThroughNatsFails() {
    var playbackSessions = playbackServiceBuilder(streams).build();
    var bridges = new StaticListableBeanFactory();
    bridges.addBean(
        "bridge",
        unconnectedBridgeBuilder(playbackSessions, new UnavailableMediaFiles())
            .meterRegistry(meterRegistry)
            .build());
    var changes =
        new PlaybackSessionChanges(
            changesThrough(Runnable::run),
            bridges.getBeanProvider(PlaybackSessionEventBridge.class),
            playbackSessions);
    var start = startPlaybackBuilder().build();
    var playbackSessionId = acceptedPlayback(playbackSessions.start(start)).playbackSessionId();
    var operation = new RecordingSubscriber<PlaybackSessionChanges.Notice>(Long.MAX_VALUE);
    changes.owned(playbackSessionId, start.identity().playbackAuthority()).subscribe(operation);

    changes.changedHere(playbackSessionId);

    assertThat(operation.take()).isEqualTo(new PlaybackSessionChanges.Notice.Changed());
    assertThat(
            meterRegistry
                .counter(
                    LibraryEventListener.PUBLICATION_FAILURES_METRIC,
                    "field",
                    "playbackSessionChanged")
                .count())
        .isEqualTo(1);
  }
}
