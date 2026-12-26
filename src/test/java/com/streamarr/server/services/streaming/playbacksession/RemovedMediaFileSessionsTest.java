package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Removed Media File Sessions Tests")
class RemovedMediaFileSessionsTest {

  private final FakeMediaFileRepository storedMediaFiles = new FakeMediaFileRepository();

  @Test
  @DisplayName(
      "Should end stream sessions whose media files are gone and keep the rest when another server"
          + " instance removes a library")
  void shouldEndStreamSessionsWhoseMediaFilesAreGoneWhenAnotherServerInstanceRemovesALibrary() {
    var streams = new FakeStreamingService();
    var kept = buildSessionForMediaFile(storedMediaFile().getId());
    streams.addSession(kept);
    streams.addSession(buildSessionForMediaFile(UUID.randomUUID()));

    removedMediaFileSessionsBuilder(streams)
        .mediaFileRepository(storedMediaFiles)
        .build()
        .endWhereMediaFilesNoLongerExist();

    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(kept.getStreamSessionId());
  }

  @Test
  @DisplayName(
      "Should close pending playback whose media file is gone and keep stored media's playback when"
          + " another server instance removes a library")
  void shouldClosePendingPlaybackWhoseMediaFileIsGoneWhenAnotherServerInstanceRemovesALibrary() {
    var streams = new FakeCreatingStreamingService();
    var work = new ArrayDeque<Runnable>();
    var playback = playbackServiceBuilder(streams).executor(work::add).build();
    var removed = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(removed));
    var stored = startPlaybackBuilder().mediaFileId(storedMediaFile().getId()).build();
    var retained = acceptedPlayback(playback.start(stored));
    var oldChild = initial.currentFormatAttempt().registration();
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(oldChild, UUID.randomUUID(), "default"));
    streams.endStreamSession(oldChild);
    assertThat(
            playback.access(playbackRequest(initial, removed)).orElseThrow().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getMediaFileId)
        .doesNotContain(removed.mediaFileId());

    removedMediaFileSessionsBuilder(streams)
        .playbackSessionService(playback)
        .mediaFileRepository(storedMediaFiles)
        .build()
        .endWhereMediaFilesNoLongerExist();
    work.forEach(Runnable::run);

    assertThat(playback.access(playbackRequest(initial, removed))).isEmpty();
    assertThat(playback.access(playbackRequest(retained, stored))).contains(retained);
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .as("stream sessions after the pending replacement work ran")
        .containsExactly(retained.currentFormatAttempt().streamSessionId());
  }

  @Test
  @DisplayName(
      "Should close playback that a ServerAdmin ended while it started again when its media file is"
          + " gone")
  void shouldClosePlaybackThatAServerAdminEndedWhileItStartedAgainWhenItsMediaFileIsGone() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var session = buildSessionForMediaFile(UUID.randomUUID());
    var playbackSessionId = session.getPlaybackSessionId();
    streams.whileStartingAgain(() -> playback.administrativelyEnd(playbackSessionId));
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playbackSessionId)
            .identity(StreamSessionFixture.identityFor(session.getAuthority()))
            .streamSession(session)
            .build());
    assertThat(playback.holds(playbackSessionId)).isTrue();

    removedMediaFileSessionsBuilder(streams)
        .playbackSessionService(playback)
        .mediaFileRepository(storedMediaFiles)
        .build()
        .endWhereMediaFilesNoLongerExist();

    assertThat(playback.holds(playbackSessionId)).isFalse();
  }

  @Test
  @DisplayName("Should hide both removed files when the first stream cleanup is in progress")
  void shouldHideBothRemovedFilesWhenTheFirstStreamCleanupIsInProgress() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var removed = List.of(startPlaybackBuilder().build(), startPlaybackBuilder().build());
    var kept = startPlaybackBuilder().build();
    removed.forEach(playback::start);
    playback.start(kept);
    var listedDuringTheFirstCleanup = new ArrayList<UUID>();
    var readableDuringTheFirstCleanup = new ArrayList<StartPlaybackSessionCommand>();
    streams.beforeNextEnd(() -> {
      playback.activity().stream()
          .map(PlaybackSessionActivity::mediaFileId)
          .forEach(listedDuringTheFirstCleanup::add);
      Stream.concat(removed.stream(), Stream.of(kept))
          .filter(start -> isReadable(playback, start))
          .forEach(readableDuringTheFirstCleanup::add);
    });

    removedMediaFileSessionsBuilder(streams)
        .playbackSessionService(playback)
        .build()
        .end(Set.of(removed.getFirst().mediaFileId(), removed.getLast().mediaFileId()));

    assertThat(listedDuringTheFirstCleanup).containsExactly(kept.mediaFileId());
    assertThat(readableDuringTheFirstCleanup).containsExactly(kept);
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getMediaFileId)
        .containsExactly(kept.mediaFileId());
  }

  @Test
  @DisplayName("Should read no media files when this server instance holds no sessions")
  void shouldReadNoMediaFilesWhenThisServerInstanceHoldsNoSessions() {
    var streams = new FakeStreamingService();

    removedMediaFileSessionsBuilder(streams)
        .mediaFileRepository(storedMediaFiles)
        .build()
        .endWhereMediaFilesNoLongerExist();

    assertThat(storedMediaFiles.findAllByIdReads()).isZero();
  }

  @Test
  @DisplayName(
      "Should keep sessions and return normally when PostgreSQL cannot tell which media files"
          + " exist")
  void shouldKeepSessionsAndReturnNormallyWhenPostgresqlCannotTellWhichMediaFilesExist() {
    var streams = new FakeStreamingService();
    var session = buildSessionForMediaFile(UUID.randomUUID());
    streams.addSession(session);
    var checking =
        removedMediaFileSessionsBuilder(streams).mediaFileRepository(storedMediaFiles).build();
    storedMediaFiles.failNextFindAllByIdWith(
        new DataAccessResourceFailureException("PostgreSQL is unavailable"));

    assertThatCode(checking::endWhereMediaFilesNoLongerExist).doesNotThrowAnyException();
    assertThat(streams.getAllSessions()).containsExactly(session);
  }

  @Test
  @DisplayName(
      "Should return normally and count no failed media file read when listing this server"
          + " instance's stream sessions fails")
  void shouldReturnNormallyAndCountNoFailedMediaFileReadWhenListingStreamSessionsFails() {
    var streams = new FakeCreatingStreamingService();
    var meters = new SimpleMeterRegistry();
    var checking =
        removedMediaFileSessionsBuilder(streams)
            .mediaFileRepository(storedMediaFiles)
            .containedFailures(new ContainedFailureMetrics(meters))
            .build();
    streams.afterNextSnapshot(() -> {
      throw new IllegalStateException("The stream session registry is unavailable");
    });

    assertThatCode(checking::endWhereMediaFilesNoLongerExist).doesNotThrowAnyException();
    assertThat(
            meters
                .counter(
                    "streamarr.streaming.contained_failures",
                    "operation",
                    "removed_media_file_read")
                .count())
        .as("failed media file reads")
        .isZero();
  }

  private static boolean isReadable(
      PlaybackSessionService playback, StartPlaybackSessionCommand start) {
    return playback
        .access(new PlaybackSessionRequest(start.playbackSessionId(), start.identity()))
        .isPresent();
  }

  private MediaFile storedMediaFile() {
    return storedMediaFiles.save(
        MediaFile.builder().filepathUri("file:///media/" + UUID.randomUUID() + ".mkv").build());
  }

  private StreamSession buildSessionForMediaFile(UUID mediaFileId) {
    return StreamSessionFixture.defaultSessionBuilder().mediaFileId(mediaFileId).build();
  }
}
