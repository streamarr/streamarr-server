package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSubtitleBroadcasterFixture.broadcasterDeliveringAtOnce;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Subtitle Event Listener Tests")
class PlaybackSubtitleEventListenerTest {

  private final KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      broadcaster = broadcasterDeliveringAtOnce();
  private final PlaybackSubtitleEventListener listener =
      new PlaybackSubtitleEventListener(broadcaster);

  @Test
  @DisplayName("Should pass the finished extraction only to the operations of its playback session")
  void shouldPassTheFinishedExtractionOnlyToTheOperationsOfItsPlaybackSession() {
    var playbackSessionId = UUID.randomUUID();
    var received = subscribe(playbackSessionId);
    var secondOperation = subscribe(playbackSessionId);
    var otherPlaybackSession = subscribe(UUID.randomUUID());
    var finished =
        new PlaybackSubtitleExtractionFinishedEvent(playbackSessionId, UUID.randomUUID());

    listener.onPlaybackSubtitleExtractionFinished(finished);

    assertThat(received).containsExactly(finished);
    assertThat(secondOperation).containsExactly(finished);
    assertThat(otherPlaybackSession).isEmpty();
  }

  private List<PlaybackSubtitleExtractionFinishedEvent> subscribe(UUID playbackSessionId) {
    var received = new CopyOnWriteArrayList<PlaybackSubtitleExtractionFinishedEvent>();
    broadcaster.register(playbackSessionId).subscribe(received::add);
    return received;
  }
}
