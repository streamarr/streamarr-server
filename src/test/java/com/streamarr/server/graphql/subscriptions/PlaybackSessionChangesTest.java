package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionBroadcasterFixture.changesThrough;
import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@Tag("UnitTest")
@DisplayName("Playback Session Changes Tests")
class PlaybackSessionChangesTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();

  @Test
  @DisplayName(
      "Should hand a change here to its owner's operation when NATS connects the server instances")
  void shouldHandAChangeHereToItsOwnersOperationWhenNatsConnectsTheServerInstances() {
    var playbackSessions = playbackServiceBuilder(streams).build();
    var bridges = new StaticListableBeanFactory();
    bridges.addBean(
        "bridge",
        unconnectedBridgeBuilder(playbackSessions, new FakeMediaFileRepository()).build());
    var changes =
        new PlaybackSessionChanges(
            changesThrough(Runnable::run),
            bridges.getBeanProvider(PlaybackSessionEventBridge.class));
    var start = startPlaybackBuilder().build();
    var playbackSessionId = acceptedPlayback(playbackSessions.start(start)).playbackSessionId();
    var owner = start.identity().playbackAuthority();
    var operation = new RecordingSubscriber<PlaybackSessionChange>(Long.MAX_VALUE);
    changes.owned(playbackSessionId, owner).subscribe(operation);

    changes.changedHere(playbackSessionId);

    var change = operation.take();
    assertThat(change.details().id()).isEqualTo(playbackSessionId);
    assertThat(change.owner()).isEqualTo(owner);
  }
}
