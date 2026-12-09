package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Issue #508's notice: a stream session that started before its media file's subtitle extraction
 * was stored learns that the extraction finished. Each stream session starts on the extraction that
 * is stored then, as the HLS streaming service starts it.
 */
@Tag("UnitTest")
@DisplayName("Subtitle Extraction Notice Tests")
class SubtitleExtractionNoticeTest {

  private static final SubtitleRendition ENGLISH = rendition(0, "English");
  private static final SubtitleRendition FRENCH = rendition(1, "French");

  private final Map<UUID, StreamSessionSubtitles> storedExtractions = new ConcurrentHashMap<>();
  private final SubtitleRenditionSource stored = (mediaFileId, _) -> storedFor(mediaFileId);
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams).eventPublisher(events).build();
  private final ReplacementSubtitleTracks replacementTracks = new ReplacementSubtitleTracks(stored);
  private final SubtitleExtractionAnnouncer announcer =
      new SubtitleExtractionAnnouncer(playback, replacementTracks, events);
  private boolean directPlay;

  @BeforeEach
  void startEachStreamSessionOnTheExtractionStoredThen() {
    streams.shapeSessionsByCommand(
        (command, session) -> {
          var started = session.subtitles(storedFor(command.mediaFileId()));
          if (!directPlay) {
            return started;
          }

          return started.delivery(StreamDelivery.DIRECT_PLAY).sourceContainer(SourceContainer.MP4);
        });
  }

  @Test
  @DisplayName(
      "Should tell the playback session when its media file's extraction finishes after its stream"
          + " session started")
  void
      shouldTellThePlaybackSessionWhenItsMediaFilesExtractionFinishesAfterItsStreamSessionStarted() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    var withoutTracks = replacementTracks.of(streamSessionOf(started));

    storeExtraction(command.mediaFileId(), ENGLISH, FRENCH);
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));

    assertThat(withoutTracks).isEmpty();
    assertThat(toldPlaybackSessions()).containsExactly(started.playbackSessionId());
    assertThat(replacementTracks.of(streamSessionOf(started))).containsExactly(ENGLISH, FRENCH);
  }

  @Test
  @DisplayName("Should tell every playback session of the media file whose extraction finished")
  void shouldTellEveryPlaybackSessionOfTheMediaFileWhoseExtractionFinished() {
    var command = startPlaybackBuilder().build();
    var first = acceptedPlayback(playback.start(command));
    var second = acceptedPlayback(playback.start(command));
    var otherFile = acceptedPlayback(playback.start(startPlaybackBuilder().build()));

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions())
        .containsExactlyInAnyOrder(first.playbackSessionId(), second.playbackSessionId())
        .doesNotContain(otherFile.playbackSessionId());
  }

  @Test
  @DisplayName(
      "Should tell a direct-play stream session when its media file's extraction finishes after it"
          + " started")
  void shouldTellADirectPlayStreamSessionWhenItsMediaFilesExtractionFinishesAfterItStarted() {
    directPlay = true;
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions()).containsExactly(started.playbackSessionId());
    assertThat(replacementTracks.of(streamSessionOf(started))).containsExactly(ENGLISH);
  }

  @Test
  @DisplayName("Should tell nothing when the stream session started on the stored extraction")
  void shouldTellNothingWhenTheStreamSessionStartedOnTheStoredExtraction() {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId(), ENGLISH);
    acceptedPlayback(playback.start(command));

    finishExtraction(command.mediaFileId(), ENGLISH, FRENCH);

    assertThat(toldPlaybackSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should tell nothing when the finished extraction holds no text track")
  void shouldTellNothingWhenTheFinishedExtractionHoldsNoTextTrack() {
    var command = startPlaybackBuilder().build();
    acceptedPlayback(playback.start(command));

    finishExtraction(command.mediaFileId());

    assertThat(toldPlaybackSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should tell nothing when the playback session ended before the extraction finished")
  void shouldTellNothingWhenThePlaybackSessionEndedBeforeTheExtractionFinished() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    playback.close(playbackRequest(started, command));

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should tell nothing when the playback session's format attempt failed")
  void shouldTellNothingWhenThePlaybackSessionsFormatAttemptFailed() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .streamSessionId(started.currentFormatAttempt().streamSessionId())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should tell a stream session once when its extraction's completion is replayed")
  void shouldTellAStreamSessionOnceWhenItsExtractionsCompletionIsReplayed() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    finishExtraction(command.mediaFileId(), ENGLISH);

    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    finishExtraction(startPlaybackBuilder().build().mediaFileId(), FRENCH);
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));

    assertThat(toldPlaybackSessions()).containsExactly(started.playbackSessionId());
  }

  // The stored extraction was dropped, and the next format attempt started before the new one.
  @Test
  @DisplayName(
      "Should tell the playback session again when its next stream session also started without"
          + " the extraction")
  void shouldTellThePlaybackSessionAgainWhenItsNextStreamSessionAlsoStartedWithoutTheExtraction() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    finishExtraction(command.mediaFileId(), ENGLISH);
    storedExtractions.remove(command.mediaFileId());
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            started.currentFormatAttempt().streamSessionId(), UUID.randomUUID(), "default"));

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions())
        .containsExactly(started.playbackSessionId(), started.playbackSessionId());
  }

  @Test
  @DisplayName("Should list no replacement track when a stream session serves its extraction")
  void shouldListNoReplacementTrackWhenAStreamSessionServesItsExtraction() {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId(), ENGLISH);
    var started = acceptedPlayback(playback.start(command));

    storeExtraction(command.mediaFileId(), ENGLISH, FRENCH);

    assertThat(replacementTracks.of(streamSessionOf(started))).isEmpty();
  }

  // Direct play serves no subtitle rendition, so every text track of its extraction needs a
  // replacement stream session.
  @Test
  @DisplayName(
      "Should list the text tracks of its own extraction when a direct-play stream session started"
          + " on one")
  void shouldListTheTextTracksOfItsOwnExtractionWhenADirectPlayStreamSessionStartedOnOne() {
    directPlay = true;
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId(), ENGLISH);
    var started = acceptedPlayback(playback.start(command));

    storeExtraction(command.mediaFileId(), ENGLISH, FRENCH);

    assertThat(replacementTracks.of(streamSessionOf(started))).containsExactly(ENGLISH);
  }

  private void finishExtraction(UUID mediaFileId, SubtitleRendition... textTracks) {
    storeExtraction(mediaFileId, textTracks);
    announcer.onSubtitleExtractionFinished(new SubtitleExtractionFinishedEvent(mediaFileId));
  }

  private StreamSessionSubtitles storedFor(UUID mediaFileId) {
    return storedExtractions.getOrDefault(mediaFileId, StreamSessionSubtitles.none());
  }

  private void storeExtraction(UUID mediaFileId, SubtitleRendition... textTracks) {
    storedExtractions.put(
        mediaFileId, StreamSessionSubtitles.of(UUID.randomUUID(), List.of(textTracks)));
  }

  private List<UUID> toldPlaybackSessions() {
    return events.getEventsOfType(PlaybackSubtitleExtractionFinishedEvent.class).stream()
        .map(PlaybackSubtitleExtractionFinishedEvent::playbackSessionId)
        .toList();
  }

  private static StreamSession streamSessionOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private static SubtitleRendition rendition(int trackNumber, String name) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.empty())
        .build();
  }
}
