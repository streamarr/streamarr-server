package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackSubtitleBroadcasterFixture.broadcasterDeliveringAtOnce;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@Tag("UnitTest")
@DisplayName("Playback Subtitle Event Listener Tests")
class PlaybackSubtitleEventListenerTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final PlaybackSessionService playbackSessions =
      playbackServiceBuilder(new FakeCreatingStreamingService()).build();
  private final StaticListableBeanFactory bridges = new StaticListableBeanFactory();
  private final FinishedSubtitleExtractions extractions =
      new FinishedSubtitleExtractions(
          broadcasterDeliveringAtOnce(),
          bridges.getBeanProvider(PlaybackSessionEventBridge.class),
          playbackSessions);
  private final PlaybackSubtitleEventListener listener =
      new PlaybackSubtitleEventListener(extractions);

  @Test
  @DisplayName(
      "Should pass the finished extraction only to its owner's operations of its playback session")
  void shouldPassTheFinishedExtractionOnlyToItsOwnersOperationsOfItsPlaybackSession() {
    var start = startPlaybackBuilder().build();
    var owner = start.identity().playbackAuthority();
    var finished = finishedExtractionOf(start);
    var received = subscribe(finished.playbackSessionId(), owner);
    var secondOperation = subscribe(finished.playbackSessionId(), owner);
    var anotherSignIn = subscribe(finished.playbackSessionId(), anotherSignInOf(owner));
    var otherPlaybackSession = subscribe(UUID.randomUUID(), owner);

    listener.onPlaybackSubtitleExtractionFinished(finished);

    var told = new FinishedSubtitleExtractions.Notice.FinishedHere(finished.streamSessionId());
    assertThat(received).containsExactly(told);
    assertThat(secondOperation).containsExactly(told);
    assertThat(anotherSignIn).isEmpty();
    assertThat(otherPlaybackSession).isEmpty();
  }

  // ADR 0120: playback never depends on NATS, so local subscribers hear of it regardless.
  @Test
  @DisplayName(
      "Should pass the finished extraction to its owner's operation when reading it to publish"
          + " through NATS fails")
  void shouldPassTheFinishedExtractionToItsOwnersOperationWhenReadingItToPublishFails() {
    bridges.addBean(
        "bridge",
        unconnectedBridgeBuilder(playbackSessions, new UnavailableMediaFiles())
            .meterRegistry(meterRegistry)
            .build());
    var start = startPlaybackBuilder().build();
    var finished = finishedExtractionOf(start);
    var received = subscribe(finished.playbackSessionId(), start.identity().playbackAuthority());

    listener.onPlaybackSubtitleExtractionFinished(finished);

    assertThat(received)
        .containsExactly(
            new FinishedSubtitleExtractions.Notice.FinishedHere(finished.streamSessionId()));
    assertThat(
            meterRegistry
                .counter(
                    LibraryEventListener.PUBLICATION_FAILURES_METRIC,
                    "field",
                    "playbackSubtitleExtractionFinished")
                .count())
        .isEqualTo(1);
  }

  // The notice that the announcer publishes for the current stream session of the playback session.
  private PlaybackSubtitleExtractionFinishedEvent finishedExtractionOf(
      StartPlaybackSessionCommand start) {
    var playback = acceptedPlayback(playbackSessions.start(start));
    return new PlaybackSubtitleExtractionFinishedEvent(
        playback.playbackSessionId(), playback.currentFormatAttempt().streamSessionId());
  }

  private static PlaybackAuthority anotherSignInOf(PlaybackAuthority owner) {
    return PlaybackAuthority.builder()
        .authSessionId(UUID.randomUUID())
        .accountId(owner.accountId())
        .householdId(owner.householdId())
        .profileId(owner.profileId())
        .build();
  }

  private List<FinishedSubtitleExtractions.Notice> subscribe(
      UUID playbackSessionId, PlaybackAuthority caller) {
    var received = new CopyOnWriteArrayList<FinishedSubtitleExtractions.Notice>();
    extractions.owned(playbackSessionId, caller).subscribe(received::add);
    return received;
  }
}
