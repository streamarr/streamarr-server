package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Removed Media File Sweeper Tests")
class RemovedMediaFileSweeperTest {

  private final FakeMediaFileRepository storedMediaFiles = new FakeMediaFileRepository();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService playback = playbackServiceBuilder(streams).build();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final RemovedMediaFileSessions sessions =
      removedMediaFileSessionsBuilder(streams)
          .playbackSessionService(playback)
          .mediaFileRepository(storedMediaFiles)
          .containedFailures(new ContainedFailureMetrics(meters))
          .build();

  @Test
  @DisplayName(
      "Should end removed media playback at the next sweep when the read on its removal failed")
  void shouldEndRemovedMediaPlaybackAtTheNextSweepWhenTheReadOnItsRemovalFailed() {
    var removed = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(removed));
    var stored = startPlaybackBuilder().mediaFileId(storedMediaFile().getId()).build();
    var retained = acceptedPlayback(playback.start(stored));
    storedMediaFiles.failNextFindAllByIdWith(
        new DataAccessResourceFailureException("PostgreSQL is unavailable"));
    sessions.endWhereMediaFilesNoLongerExist();
    assertThat(playback.access(playbackRequest(initial, removed)))
        .as("the removed media file's playback after the failed read")
        .contains(initial);
    assertThat(
            meters
                .counter(
                    "streamarr.streaming.contained_failures",
                    "operation",
                    "removed_media_file_read")
                .count())
        .isEqualTo(1);

    new RemovedMediaFileSweeper(sessions).sweep();

    assertThat(playback.access(playbackRequest(initial, removed))).isEmpty();
    assertThat(playback.access(playbackRequest(retained, stored))).contains(retained);
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(retained.currentFormatAttempt().streamSessionId());
  }

  private MediaFile storedMediaFile() {
    return storedMediaFiles.save(
        MediaFile.builder().filepathUri("file:///media/" + UUID.randomUUID() + ".mkv").build());
  }
}
