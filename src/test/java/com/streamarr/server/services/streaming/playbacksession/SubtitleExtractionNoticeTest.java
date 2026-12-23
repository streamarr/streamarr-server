package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.underANewPlaybackSessionId;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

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
  private final AtomicInteger announcerReads = new AtomicInteger();
  private boolean storeUnreadable;
  private final SubtitleRenditionSource stored =
      (mediaFile, _) -> {
        announcerReads.incrementAndGet();
        if (storeUnreadable) {
          throw new DataAccessResourceFailureException("The database is unreachable");
        }

        return storedFor(mediaFile.getId());
      };
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams).eventPublisher(this::publishAsSpringDoes).build();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final ReplacementSubtitleTracks replacementTracks =
      new ReplacementSubtitleTracks(stored, mediaFiles);
  private final SubtitleExtractionAnnouncer announcer =
      SubtitleExtractionAnnouncer.builder()
          .playbackSessions(playback)
          .replacementTracks(replacementTracks)
          .eventPublisher(this::publishNotice)
          .containedFailures(new ContainedFailureMetrics(meterRegistry))
          .checkExecutor(Runnable::run)
          .build();
  private boolean directPlay;
  private boolean noticeUndeliverable;
  private Runnable afterTheNextStreamSessionReadTheStore = () -> {};

  @BeforeEach
  void startEachStreamSessionOnTheExtractionStoredThen() {
    streams.shapeSessionsByCommand((command, session) -> {
      var mediaFile = buildMatchedMediaFile(UUID.randomUUID());
      mediaFile.setId(command.mediaFileId());
      mediaFiles.save(mediaFile);
      var started = session.subtitles(storedFor(command.mediaFileId()));
      var interleaved = afterTheNextStreamSessionReadTheStore;
      afterTheNextStreamSessionReadTheStore = () -> {};
      interleaved.run();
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
    assertThat(told()).containsExactly(noticeFor(started));
    assertThat(replacementTracks.of(streamSessionOf(started))).containsExactly(ENGLISH, FRENCH);
  }

  // The next stream session read the store before the extraction was stored, and it became the
  // current one after the extraction's completion was announced.
  @Test
  @DisplayName(
      "Should tell the playback session when the extraction finished while its next stream session"
          + " started")
  void shouldTellThePlaybackSessionWhenTheExtractionFinishedWhileItsNextStreamSessionStarted() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    afterTheNextStreamSessionReadTheStore = () -> finishExtraction(command.mediaFileId(), ENGLISH);

    startTheNextFormatAttemptOf(started);

    var current = playback.access(playbackRequest(started, command)).orElseThrow();
    assertThat(current.currentFormatAttempt().streamSessionId())
        .isNotEqualTo(started.currentFormatAttempt().streamSessionId());
    assertThat(told()).containsExactly(noticeFor(current));
  }

  @Test
  @DisplayName(
      "Should tell a stream session once when the completion is replayed after the stream session"
          + " became the current one")
  void shouldTellAStreamSessionOnceWhenTheCompletionIsReplayedAfterItBecameTheCurrentOne() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    afterTheNextStreamSessionReadTheStore = () -> finishExtraction(command.mediaFileId(), ENGLISH);
    startTheNextFormatAttemptOf(started);

    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    announcer.onPlaybackSessionChanged(
        new PlaybackSessionChangedEvent(started.playbackSessionId()));

    assertThat(toldPlaybackSessions()).containsExactly(started.playbackSessionId());
  }

  // A stream request starts the playback session again before the listeners hear that it closed,
  // so the announcer still knows what it told the ended start.
  @Test
  @DisplayName(
      "Should tell a stream session again when it started again on the decisions of a start that"
          + " was told")
  void shouldTellAStreamSessionAgainWhenItStartedAgainOnTheDecisionsOfAStartThatWasTold() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    finishExtraction(command.mediaFileId(), ENGLISH);
    var restarted =
        defaultSessionBuilder()
            .registration(
                StreamSessionRegistration.forStartOf(
                    started.currentFormatAttempt().streamSessionId()))
            .mediaFileId(command.mediaFileId())
            .build();
    var startAgain =
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(command.playbackSessionId())
            .identity(command.identity())
            .streamSession(restarted)
            .build();
    var beforeTheClose = new AtomicReference<Runnable>(() -> playback.startAgain(startAgain));
    events.whilePublishing(
        _ -> Optional.ofNullable(beforeTheClose.getAndSet(null)).ifPresent(Runnable::run));

    streams.endSessionIfLastAccessedBefore(
        streamSessionOf(started).getRegistration(), Instant.MAX, playback::closeOwningStream);

    assertThat(streams.getAllSessions()).containsExactly(restarted);
    assertThat(told()).containsExactly(noticeFor(started), noticeFor(started));
  }

  // A playback session changes with every timeline report, so a change must not read the store
  // again for a stream session that the announcer already looked at.
  @Test
  @DisplayName(
      "Should read the stored extraction once when the playback session of a stream session keeps"
          + " changing")
  void shouldReadTheStoredExtractionOnceWhenThePlaybackSessionOfAStreamSessionKeepsChanging() {
    var started = acceptedPlayback(playback.start(startPlaybackBuilder().build()));
    var readsWhenItBecameCurrent = announcerReads.get();

    announcer.onPlaybackSessionChanged(
        new PlaybackSessionChangedEvent(started.playbackSessionId()));
    announcer.onPlaybackSessionChanged(
        new PlaybackSessionChangedEvent(started.playbackSessionId()));

    assertThat(readsWhenItBecameCurrent).isEqualTo(1);
    assertThat(announcerReads).hasValue(1);
    assertThat(told()).isEmpty();
  }

  @Test
  @DisplayName("Should tell every playback session of the media file whose extraction finished")
  void shouldTellEveryPlaybackSessionOfTheMediaFileWhoseExtractionFinished() {
    var command = startPlaybackBuilder().build();
    var first = acceptedPlayback(playback.start(command));
    var second = acceptedPlayback(playback.start(underANewPlaybackSessionId(command)));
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
            .registration(started.currentFormatAttempt().registration())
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
    startTheNextFormatAttemptOf(started);

    finishExtraction(command.mediaFileId(), ENGLISH);

    assertThat(toldPlaybackSessions())
        .containsExactly(started.playbackSessionId(), started.playbackSessionId());
  }

  // A format attempt whose start fails is discarded with its stream session, so the announcer's
  // failed read must not reach the code that started the stream session.
  @Test
  @DisplayName(
      "Should keep the playback session playing when the stored extraction cannot be read as its"
          + " first stream session starts")
  void
      shouldKeepThePlaybackSessionPlayingWhenTheStoredExtractionCannotBeReadAsItsFirstStreamSessionStarts() {
    var command = startPlaybackBuilder().build();
    storeUnreadable = true;

    var started = acceptedPlayback(playback.start(command));

    assertThat(playback.access(playbackRequest(started, command)))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(started.currentFormatAttempt());
    assertThat(streams.getAllSessions()).containsExactly(streamSessionOf(started));
    assertThat(noticeFailures()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep the next stream session playing when the stored extraction cannot be read as it"
          + " becomes the current one")
  void
      shouldKeepTheNextStreamSessionPlayingWhenTheStoredExtractionCannotBeReadAsItBecomesTheCurrentOne() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    storeUnreadable = true;

    startTheNextFormatAttemptOf(started);

    var current = playback.access(playbackRequest(started, command)).orElseThrow();
    assertThat(current.currentFormatAttempt().streamSessionId())
        .isNotEqualTo(started.currentFormatAttempt().streamSessionId());
    assertThat(streams.getAllSessions()).containsExactly(streamSessionOf(current));
    assertThat(noticeFailures()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should tell the stream session at its next change when the stored extraction could not be"
          + " read as the extraction finished")
  void
      shouldTellTheStreamSessionAtItsNextChangeWhenTheStoredExtractionCouldNotBeReadAsTheExtractionFinished() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    storeUnreadable = true;
    finishExtraction(command.mediaFileId(), ENGLISH);
    var toldWhileUnreadable = List.copyOf(told());
    storeUnreadable = false;

    changeTwice(started);

    assertThat(toldWhileUnreadable).isEmpty();
    assertThat(told()).containsExactly(noticeFor(started));
    assertThat(noticeFailures()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should tell the stream session at its next change when its notice was not sent")
  void shouldTellTheStreamSessionAtItsNextChangeWhenItsNoticeWasNotSent() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    noticeUndeliverable = true;
    finishExtraction(command.mediaFileId(), ENGLISH);
    var toldWhileUndeliverable = List.copyOf(told());
    noticeUndeliverable = false;

    changeTwice(started);

    assertThat(toldWhileUndeliverable).isEmpty();
    assertThat(told()).containsExactly(noticeFor(started));
    assertThat(noticeFailures()).isEqualTo(1);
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

  // Spring calls the announcer on the thread that publishes a playback session's change.
  private void publishAsSpringDoes(Object event) {
    events.publishEvent(event);
    if (event instanceof PlaybackSessionChangedEvent changed) {
      announcer.onPlaybackSessionChanged(changed);
    }
  }

  private void publishNotice(Object notice) {
    if (noticeUndeliverable) {
      throw new IllegalStateException("The notice's listener failed");
    }

    events.publishEvent(notice);
  }

  // A playback session changes with each timeline report of its client.
  private void changeTwice(PlaybackSessionSnapshot snapshot) {
    var changed = new PlaybackSessionChangedEvent(snapshot.playbackSessionId());
    announcer.onPlaybackSessionChanged(changed);
    announcer.onPlaybackSessionChanged(changed);
  }

  private double noticeFailures() {
    return meterRegistry
        .counter(
            "streamarr.streaming.contained_failures", "operation", "subtitle_extraction_notice")
        .count();
  }

  private void startTheNextFormatAttemptOf(PlaybackSessionSnapshot snapshot) {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            snapshot.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));
  }

  private List<PlaybackSubtitleExtractionFinishedEvent> told() {
    return events.getEventsOfType(PlaybackSubtitleExtractionFinishedEvent.class);
  }

  private List<UUID> toldPlaybackSessions() {
    return told().stream().map(PlaybackSubtitleExtractionFinishedEvent::playbackSessionId).toList();
  }

  private static PlaybackSubtitleExtractionFinishedEvent noticeFor(
      PlaybackSessionSnapshot snapshot) {
    return new PlaybackSubtitleExtractionFinishedEvent(
        snapshot.playbackSessionId(), snapshot.currentFormatAttempt().streamSessionId());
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
