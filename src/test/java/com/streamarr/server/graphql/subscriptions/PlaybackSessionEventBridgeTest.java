package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Session Event Bridge Tests")
class PlaybackSessionEventBridgeTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();

  @Test
  @DisplayName(
      "Should count the failure and leave playback unharmed when reading a change to publish fails")
  void shouldCountTheFailureAndLeavePlaybackUnharmedWhenReadingAChangeToPublishFails() {
    var mediaFiles = new UnavailableMediaFiles();
    var playbackSessions = playbackServiceBuilder(streams).build();
    var bridge =
        unconnectedBridgeBuilder(playbackSessions, mediaFiles).meterRegistry(meterRegistry).build();
    var playback = acceptedPlayback(playbackSessions.start(startPlaybackBuilder().build()));
    var changed = new PlaybackSessionChangedEvent(playback.playbackSessionId());

    assertThatCode(() -> bridge.onPlaybackSessionChanged(changed)).doesNotThrowAnyException();

    assertThat(
            meterRegistry
                .counter(
                    LibraryEventListener.PUBLICATION_FAILURES_METRIC,
                    "field",
                    "playbackSessionChanged")
                .count())
        .isEqualTo(1);
  }

  private static final class UnavailableMediaFiles extends FakeMediaFileRepository {

    @Override
    public Optional<MediaFile> findById(UUID id) {
      throw new IllegalStateException("The database is unavailable");
    }
  }
}
