package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitLatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.common.util.concurrent.Uninterruptibles;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The announcer as the server runs it: it reads the stored extraction on its own threads. A read
 * that waits holds back no playback session, and no stream session is told twice or missed.
 */
@Tag("UnitTest")
@DisplayName("Subtitle Extraction Notice Contention Tests")
class SubtitleExtractionNoticeContentionTest {

  // A caller that waited for the held read would never return.
  private static final Duration RETURN_BOUND = Duration.ofSeconds(10);
  private static final SubtitleRendition ENGLISH =
      SubtitleRendition.builder()
          .trackNumber(0)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.empty())
          .build();

  private final Map<UUID, StreamSessionSubtitles> storedExtractions = new ConcurrentHashMap<>();
  private final AtomicReference<UUID> mediaFileWhoseNextReadWaits = new AtomicReference<>();
  private final AtomicReference<Thread> waitingRead = new AtomicReference<>();
  private final AtomicInteger reads = new AtomicInteger();
  private final CountDownLatch readWaits = new CountDownLatch(1);
  private final CountDownLatch readMayReturn = new CountDownLatch(1);
  private final CountDownLatch clockReadWaits = new CountDownLatch(1);
  private final CountDownLatch clockReadMayReturn = new CountDownLatch(1);
  private final AtomicBoolean nextClockReadWaits = new AtomicBoolean();
  private final AtomicBoolean changesReachTheAnnouncer = new AtomicBoolean(true);
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .eventPublisher(this::publishAsSpringDoes)
          .clock(new HeldClock())
          .build();
  private final SubtitleExtractionAnnouncer announcer =
      SubtitleExtractionAnnouncer.builder()
          .playbackSessions(playback)
          .replacementTracks(
              new ReplacementSubtitleTracks((mediaFile, _) -> read(mediaFile.getId()), mediaFiles))
          .eventPublisher(events)
          .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
          .build();

  @BeforeEach
  void keepEachStreamSessionsMediaFile() {
    streams.shapeSessionsByCommand((command, session) -> {
      var mediaFile = buildMatchedMediaFile(UUID.randomUUID());
      mediaFile.setId(command.mediaFileId());
      mediaFiles.save(mediaFile);
      return session;
    });
  }

  @AfterEach
  void endTheHeldReads() {
    readMayReturn.countDown();
    clockReadMayReturn.countDown();
    announcer.close();
  }

  @Test
  @DisplayName("Should let playback sessions change and end when a stored extraction read waits")
  void shouldLetPlaybackSessionsChangeAndEndWhenAStoredExtractionReadWaits() throws Exception {
    var otherCommand = startPlaybackBuilder().build();
    var other = acceptedPlayback(playback.start(otherCommand));
    var waitingCommand = startPlaybackBuilder().build();
    storeExtraction(waitingCommand.mediaFileId());
    holdTheNextReadOf(waitingCommand.mediaFileId());

    var waiting = startWithinTheBound(waitingCommand);
    awaitLatch(readWaits);
    BoundedTask.runWithin(
        RETURN_BOUND,
        () -> {
          reportTimelineOf(other);
          reportTimelineOf(waiting);
          playback.close(playbackRequest(other, otherCommand));
          playback.close(playbackRequest(waiting, waitingCommand));
        });
    var openWhileTheReadWaited = playback.activity();
    readMayReturn.countDown();
    announcer.close();

    assertThat(openWhileTheReadWaited).isEmpty();
    assertThat(told()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should tell another playback session when its extraction finishes while a stored extraction"
          + " read waits")
  void shouldTellAnotherPlaybackSessionWhenItsExtractionFinishesWhileAStoredExtractionReadWaits()
      throws Exception {
    var otherCommand = startPlaybackBuilder().build();
    var other = acceptedPlayback(playback.start(otherCommand));
    var waitingCommand = startPlaybackBuilder().build();
    holdTheNextReadOf(waitingCommand.mediaFileId());
    startWithinTheBound(waitingCommand);
    awaitLatch(readWaits);

    storeExtraction(otherCommand.mediaFileId());
    BoundedTask.runWithin(
        RETURN_BOUND,
        () ->
            announcer.onSubtitleExtractionFinished(
                new SubtitleExtractionFinishedEvent(otherCommand.mediaFileId())));

    await().untilAsserted(() -> assertThat(told()).containsExactly(noticeFor(other)));
  }

  @Test
  @DisplayName(
      "Should tell a stream session once when it changes and its extraction's completion is"
          + " replayed while its stored extraction read waits")
  void
      shouldTellAStreamSessionOnceWhenItChangesAndItsExtractionsCompletionIsReplayedWhileItsStoredExtractionReadWaits()
          throws Exception {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId());
    holdTheNextReadOf(command.mediaFileId());
    var started = startWithinTheBound(command);
    awaitLatch(readWaits);

    reportTimelineOf(started);
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    reportTimelineOf(started);
    readMayReturn.countDown();
    announcer.close();

    assertThat(told()).containsExactly(noticeFor(started));
  }

  // The read that waits began before the extraction was stored, so it found none.
  @Test
  @DisplayName(
      "Should tell the stream session when its extraction finishes while a read that began before"
          + " it waits")
  void shouldTellTheStreamSessionWhenItsExtractionFinishesWhileAReadThatBeganBeforeItWaits()
      throws Exception {
    var command = startPlaybackBuilder().build();
    holdTheNextReadOf(command.mediaFileId());
    var started = startWithinTheBound(command);
    awaitLatch(readWaits);

    storeExtraction(command.mediaFileId());
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    readMayReturn.countDown();
    announcer.close();

    assertThat(told()).containsExactly(noticeFor(started));
  }

  @Test
  @DisplayName(
      "Should close while a stored extraction read waits, and tell no stream session and read the"
          + " store no more when the read returns")
  void shouldCloseWhileAStoredExtractionReadWaitsAndTellNoStreamSessionWhenTheReadReturns()
      throws Exception {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId());
    holdTheNextReadOf(command.mediaFileId());
    var started = startWithinTheBound(command);
    awaitLatch(readWaits);

    BoundedTask.runWithin(RETURN_BOUND, announcer::close);
    reportTimelineOf(started);
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    readMayReturn.countDown();
    awaitTheEndOfTheWaitingReadsThread();

    assertThat(told()).isEmpty();
    assertThat(reads).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should close, keep the interrupt and tell no stream session when its own close is"
          + " interrupted while a stored extraction read waits")
  void shouldCloseKeepTheInterruptAndTellNoStreamSessionWhenItsOwnCloseIsInterrupted()
      throws Exception {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId());
    holdTheNextReadOf(command.mediaFileId());
    startWithinTheBound(command);
    awaitLatch(readWaits);
    boolean closingThreadKeptItsInterrupt;

    try (var shutdown =
        BoundedTask.start(() -> {
          Thread.currentThread().interrupt();
          announcer.close();
          return Thread.currentThread().isInterrupted();
        })) {
      closingThreadKeptItsInterrupt = shutdown.await(RETURN_BOUND);
    }

    readMayReturn.countDown();
    awaitTheEndOfTheWaitingReadsThread();
    assertThat(closingThreadKeptItsInterrupt).isTrue();
    assertThat(told()).isEmpty();
  }

  // After it read the store, a check reads the playback session again, and that read waits for
  // the playback session's lock. A request that reads its clock under the lock holds the lock here.
  @Test
  @DisplayName(
      "Should tell no stream session when the announcer closes while a check that read the stored"
          + " extraction waits for the playback session")
  void shouldTellNoStreamSessionWhenTheAnnouncerClosesWhileACheckWaitsForThePlaybackSession()
      throws Exception {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId());
    holdTheNextReadOf(command.mediaFileId());
    var started = startWithinTheBound(command);
    awaitLatch(readWaits);
    nextClockReadWaits.set(true);

    try (var request =
        BoundedTask.start(() -> playback.access(playbackRequest(started, command)))) {
      awaitLatch(clockReadWaits);
      readMayReturn.countDown();
      await().until(() -> waitingRead.get().getState() == Thread.State.WAITING);
      BoundedTask.runWithin(RETURN_BOUND, announcer::close);
      clockReadMayReturn.countDown();
      request.await(RETURN_BOUND);
    }

    awaitTheEndOfTheWaitingReadsThread();
    assertThat(told()).isEmpty();
  }

  // A check first reads the playback session, and that read waits for the playback session's
  // lock. The announcer hears of this playback session only once a request holds the lock.
  @Test
  @DisplayName(
      "Should read no stored extraction when the announcer closes while a check waits for its"
          + " first read of the playback session")
  void
      shouldReadNoStoredExtractionWhenTheAnnouncerClosesWhileACheckFirstWaitsForThePlaybackSession()
          throws Exception {
    var command = startPlaybackBuilder().build();
    storeExtraction(command.mediaFileId());
    changesReachTheAnnouncer.set(false);
    var started = startWithinTheBound(command);
    nextClockReadWaits.set(true);

    try (var request =
        BoundedTask.start(() -> playback.access(playbackRequest(started, command)))) {
      awaitLatch(clockReadWaits);
      announcer.onPlaybackSessionChanged(
          new PlaybackSessionChangedEvent(started.playbackSessionId()));
      BoundedTask.runWithin(RETURN_BOUND, announcer::close);
      clockReadMayReturn.countDown();
      request.await(RETURN_BOUND);
    }

    // A second close waits for the check's thread to end.
    announcer.close();
    assertThat(reads).hasValue(0);
    assertThat(told()).isEmpty();
  }

  @Test
  @DisplayName("Should let a playback session change and end when the announcer has closed")
  void shouldLetAPlaybackSessionChangeAndEndWhenTheAnnouncerHasClosed() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    announcer.close();

    storeExtraction(command.mediaFileId());
    announcer.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(command.mediaFileId()));
    reportTimelineOf(started);
    playback.close(playbackRequest(started, command));

    assertThat(playback.activity()).isEmpty();
    assertThat(told()).isEmpty();
  }

  // The first read of the media file's extraction waits, and returns what was stored as it began.
  // No interrupt ends the wait, as none ends the read of a file on a mount that stopped answering.
  private StreamSessionSubtitles read(UUID mediaFileId) {
    reads.incrementAndGet();
    var storedAsTheReadBegan =
        storedExtractions.getOrDefault(mediaFileId, StreamSessionSubtitles.none());
    if (mediaFileWhoseNextReadWaits.compareAndSet(mediaFileId, null)) {
      waitingRead.set(Thread.currentThread());
      readWaits.countDown();
      Uninterruptibles.awaitUninterruptibly(
          readMayReturn, RETURN_BOUND.toMillis(), TimeUnit.MILLISECONDS);
    }

    return storedAsTheReadBegan;
  }

  // The announcer decides on the reading thread what to do with a read, after the read returns,
  // so the thread's end is the only signal that it has decided.
  private void awaitTheEndOfTheWaitingReadsThread() throws InterruptedException {
    assertThat(waitingRead.get().join(RETURN_BOUND)).isTrue();
  }

  private void holdTheNextReadOf(UUID mediaFileId) {
    mediaFileWhoseNextReadWaits.set(mediaFileId);
  }

  /** The system clock, whose next read waits when a test asks for that. */
  private final class HeldClock extends Clock {

    @Override
    public Instant instant() {
      if (nextClockReadWaits.compareAndSet(true, false)) {
        clockReadWaits.countDown();
        Uninterruptibles.awaitUninterruptibly(
            clockReadMayReturn, RETURN_BOUND.toMillis(), TimeUnit.MILLISECONDS);
      }

      return Instant.now();
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private void storeExtraction(UUID mediaFileId) {
    storedExtractions.put(
        mediaFileId, StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH)));
  }

  // The announcer reads the store for a stream session when it becomes the current one.
  private PlaybackSessionSnapshot startWithinTheBound(StartPlaybackSessionCommand command)
      throws Exception {
    try (var starting = BoundedTask.start(() -> playback.start(command))) {
      return acceptedPlayback(starting.await(RETURN_BOUND));
    }
  }

  private void reportTimelineOf(PlaybackSessionSnapshot snapshot) {
    playback.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(snapshot.currentFormatAttempt().streamSessionId()));
  }

  // Spring calls the announcer on the thread that publishes a playback session's change.
  private void publishAsSpringDoes(Object event) {
    if (changesReachTheAnnouncer.get() && event instanceof PlaybackSessionChangedEvent changed) {
      announcer.onPlaybackSessionChanged(changed);
    }
  }

  private List<PlaybackSubtitleExtractionFinishedEvent> told() {
    return events.getEventsOfType(PlaybackSubtitleExtractionFinishedEvent.class);
  }

  private static PlaybackSubtitleExtractionFinishedEvent noticeFor(
      PlaybackSessionSnapshot snapshot) {
    return new PlaybackSubtitleExtractionFinishedEvent(
        snapshot.playbackSessionId(), snapshot.currentFormatAttempt().streamSessionId());
  }
}
