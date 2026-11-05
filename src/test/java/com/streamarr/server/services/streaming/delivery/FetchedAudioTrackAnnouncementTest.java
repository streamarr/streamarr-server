package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

@Tag("UnitTest")
@DisplayName("Fetched Audio Track Announcement Tests")
class FetchedAudioTrackAnnouncementTest {

  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final Duration BOUND = Duration.ofSeconds(5);

  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final HoldingEventPublisher events = new HoldingEventPublisher();
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;

  @BeforeEach
  void setUp() {
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(Duration.ofMinutes(10))
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .eventPublisher(events)
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
  }

  // Ending each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() {
    events.releaseHeldAnnouncement();
    List.copyOf(runtimeRegistry.findAll()).stream()
        .map(StreamSession::getRegistration)
        .forEach(registration -> {
          runtimeRegistry.remove(registration);
          coordinator.wakeHeldRequests(registration);
        });
    requests.forEach(BoundedTask::close);
  }

  @Test
  @DisplayName(
      "Should announce each change of the fetched audio track when the client fetches media"
          + " segments of one audio rendition, then another, then the first again")
  void shouldAnnounceEachChangeOfTheFetchedAudioTrackWhenTheClientFetchesAnotherTracksSegments() {
    var sessionId = startedRenditionsSession();
    storeBothRenditions(sessionId, 3, 5);

    fetched(sessionId, DEFAULT_TRACK, 3);
    fetched(sessionId, DEFAULT_TRACK, 4);
    fetched(sessionId, OTHER_TRACK, 4);
    fetched(sessionId, OTHER_TRACK, 5);
    fetched(sessionId, DEFAULT_TRACK, 5);

    assertThat(announcements())
        .containsExactly(
            new FetchedAudioTrackChangedEvent(reg(sessionId), DEFAULT_TRACK),
            new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK),
            new FetchedAudioTrackChangedEvent(reg(sessionId), DEFAULT_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce no fetched audio track when the client fetches only an audio rendition's"
          + " initialization segment")
  void shouldAnnounceNoFetchedAudioTrackWhenTheClientFetchesOnlyAnInitializationSegment() {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, OTHER_TRACK, "init.mp4");
    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");

    assertThat(
            StoredSegments.bytes(
                coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "init.mp4")))
        .isEqualTo(renditionBytes(OTHER_TRACK, "init.mp4"));
    assertThat(announcements()).isEmpty();

    fetched(sessionId, OTHER_TRACK, 3);
    assertThat(announcements())
        .containsExactly(new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce no fetched audio track when an audio rendition's request is answered"
          + " without a segment")
  void shouldAnnounceNoFetchedAudioTrackWhenAnAudioRequestIsAnsweredWithoutASegment() {
    var sessionId = startedRenditionsSession();

    var delivery =
        coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment999999.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(announcements()).isEmpty();

    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");
    fetched(sessionId, OTHER_TRACK, 3);
    assertThat(announcements())
        .containsExactly(new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce the fetched audio track when a held audio rendition request is served once"
          + " its segment is stored")
  void shouldAnnounceTheFetchedAudioTrackWhenAHeldAudioRequestIsServed() throws Exception {
    var sessionId = startedRenditionsSession();
    var looks = transcodeExecutor.livenessChecks();
    var held =
        inFlight(
            () -> coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment1.m4s"));
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
    assertThat(announcements()).isEmpty();

    storeRendition(sessionId, OTHER_TRACK, "segment1.m4s");
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), OTHER_TRACK);

    assertThat(StoredSegments.bytes(held.await(BOUND)))
        .isEqualTo(renditionBytes(OTHER_TRACK, "segment1.m4s"));
    assertThat(announcements())
        .containsExactly(new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce the fetched audio track of each stream session when two stream sessions"
          + " fetch the same audio track")
  void shouldAnnounceTheFetchedAudioTrackOfEachStreamSessionWhenTwoFetchTheSameTrack() {
    var first = startedRenditionsSession();
    var second = startedRenditionsSession();
    storeBothRenditions(first, 3, 3);
    storeBothRenditions(second, 3, 3);

    fetched(first, OTHER_TRACK, 3);
    fetched(second, OTHER_TRACK, 3);

    assertThat(announcements())
        .containsExactly(
            new FetchedAudioTrackChangedEvent(reg(first), OTHER_TRACK),
            new FetchedAudioTrackChangedEvent(reg(second), OTHER_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce the fetched audio track again when the coordinator forgot the stream"
          + " session that last fetched it")
  void shouldAnnounceTheFetchedAudioTrackAgainWhenTheCoordinatorForgotTheStreamSession() {
    var sessionId = startedRenditionsSession();
    storeBothRenditions(sessionId, 3, 4);
    fetched(sessionId, OTHER_TRACK, 3);

    coordinator.forgetSession(reg(sessionId));
    fetched(sessionId, OTHER_TRACK, 4);

    assertThat(announcements())
        .containsExactly(
            new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK),
            new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK));
  }

  @Test
  @DisplayName(
      "Should announce last the audio track fetched last when the client fetches another track"
          + " while the announcement of its previous fetch is under way")
  void shouldAnnounceLastTheTrackFetchedLastWhenAnotherTrackIsFetchedDuringAnAnnouncement()
      throws Exception {
    var sessionId = startedRenditionsSession();
    storeBothRenditions(sessionId, 3, 4);
    events.holdNextAnnouncement();
    var first =
        inFlight(
            () -> coordinator.deliverAudioRendition(reg(sessionId), DEFAULT_TRACK, "segment3.m4s"));
    events.awaitHeldAnnouncement();
    segmentStore.holdReads(Set.of(storedName(OTHER_TRACK, "segment3.m4s")));
    var second =
        inFlight(
            () -> coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment3.m4s"));
    segmentStore.awaitHeldReaders(1);
    segmentStore.releaseReads(1);
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() -> second.isDone() || second.isBlockedOnAMonitor() || second.isWaiting());

    events.releaseHeldAnnouncement();
    assertThat(StoredSegments.bytes(first.await(BOUND)))
        .isEqualTo(renditionBytes(DEFAULT_TRACK, "segment3.m4s"));
    assertThat(StoredSegments.bytes(second.await(BOUND)))
        .isEqualTo(renditionBytes(OTHER_TRACK, "segment3.m4s"));
    var expected =
        List.of(
            new FetchedAudioTrackChangedEvent(reg(sessionId), DEFAULT_TRACK),
            new FetchedAudioTrackChangedEvent(reg(sessionId), OTHER_TRACK));
    assertThat(announcements()).isEqualTo(expected);

    fetched(sessionId, OTHER_TRACK, 4);
    assertThat(announcements()).isEqualTo(expected);
  }

  @Test
  @DisplayName(
      "Should announce no fetched audio track when the stream session ends while an audio rendition"
          + " request reads its segment")
  void shouldAnnounceNoFetchedAudioTrackWhenTheStreamSessionEndsWhileARequestReads()
      throws Exception {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");
    segmentStore.holdReads(Set.of(storedName(OTHER_TRACK, "segment3.m4s")));
    var request =
        inFlight(
            () -> coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment3.m4s"));
    segmentStore.awaitHeldReaders(1);

    runtimeRegistry.remove(reg(sessionId));
    coordinator.forgetSession(reg(sessionId));
    segmentStore.releaseReads(1);

    assertThat(StoredSegments.bytes(request.await(BOUND)))
        .isEqualTo(renditionBytes(OTHER_TRACK, "segment3.m4s"));
    assertThat(announcements()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce no fetched audio track of the restarted stream session when a request from"
          + " before the restart delivers its segment after it")
  void shouldAnnounceNoTrackOfTheRestartWhenARequestFromBeforeTheRestartDeliversAfterIt()
      throws Exception {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");
    segmentStore.holdReads(Set.of(storedName(OTHER_TRACK, "segment3.m4s")));
    var request =
        inFlight(
            () -> coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment3.m4s"));
    segmentStore.awaitHeldReaders(1);
    runtimeRegistry.remove(reg(sessionId));
    coordinator.forgetSession(reg(sessionId));
    var restart = StreamSessionRegistration.forStartOf(sessionId);
    startRenditionsSession(restart);
    storeRendition(restart, DEFAULT_TRACK, "segment3.m4s");
    StoredSegments.bytes(coordinator.deliverAudioRendition(restart, DEFAULT_TRACK, "segment3.m4s"));

    segmentStore.releaseReads(1);

    assertThat(StoredSegments.bytes(request.await(BOUND)))
        .isEqualTo(renditionBytes(OTHER_TRACK, "segment3.m4s"));
    assertThat(announcements())
        .containsExactly(new FetchedAudioTrackChangedEvent(restart, DEFAULT_TRACK));
  }

  private UUID startedRenditionsSession() {
    var sessionId = UUID.randomUUID();
    startRenditionsSession(reg(sessionId));
    return sessionId;
  }

  // A ladder session whose audio tracks 1 and 2 are audio renditions, and whose first-listed
  // variant, 480p, runs from segment 0.
  private void startRenditionsSession(StreamSessionRegistration registration) {
    var session =
        defaultLadderSessionBuilder()
            .registration(registration)
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build())
            .build();
    runtimeRegistry.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
  }

  private static SessionAudioDelivery renditions() {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(DEFAULT_TRACK)
        .renditions(
            List.of(
                new AudioRendition(DEFAULT_TRACK, AudioDecision.stereoAac()),
                new AudioRendition(OTHER_TRACK, AudioDecision.stereoAac())))
        .replacementAudioTrackStreamIndexes(List.of())
        .build();
  }

  private void fetched(UUID sessionId, int streamIndex, int segmentIndex) {
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);

    assertThat(
            StoredSegments.bytes(
                coordinator.deliverAudioRendition(reg(sessionId), streamIndex, segmentName)))
        .isEqualTo(renditionBytes(streamIndex, segmentName));
  }

  private BoundedTask<SegmentDelivery> inFlight(Callable<SegmentDelivery> request) {
    var task = BoundedTask.start(request);
    requests.add(task);
    return task;
  }

  private void storeBothRenditions(UUID sessionId, int firstSegment, int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      storeRendition(sessionId, DEFAULT_TRACK, SegmentNames.mediaSegmentName(index));
      storeRendition(sessionId, OTHER_TRACK, SegmentNames.mediaSegmentName(index));
    }
  }

  private void storeRendition(UUID sessionId, int streamIndex, String segmentName) {
    storeRendition(reg(sessionId), streamIndex, segmentName);
  }

  private void storeRendition(
      StreamSessionRegistration registration, int streamIndex, String segmentName) {
    segmentStore.addSegment(
        registration,
        storedName(streamIndex, segmentName),
        renditionBytes(streamIndex, segmentName));
  }

  private static String storedName(int streamIndex, String segmentName) {
    return SegmentNames.storedAudioRenditionSegmentName(streamIndex, segmentName);
  }

  private static byte[] renditionBytes(int streamIndex, String segmentName) {
    return "track %d %s".formatted(streamIndex, segmentName).getBytes();
  }

  private List<FetchedAudioTrackChangedEvent> announcements() {
    return events.captured.getEventsOfType(FetchedAudioTrackChangedEvent.class);
  }

  // Captures every event in the order its delivery finished. Once armed, it holds the next
  // fetched-track announcement inside its publication until the test releases it.
  private static final class HoldingEventPublisher implements ApplicationEventPublisher {

    private final CapturingEventPublisher captured = new CapturingEventPublisher();
    private final AtomicBoolean holdNext = new AtomicBoolean();
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    @Override
    public void publishEvent(Object event) {
      if (event instanceof FetchedAudioTrackChangedEvent && holdNext.compareAndSet(true, false)) {
        held.countDown();
        awaitRelease();
      }

      captured.publishEvent(event);
    }

    private void holdNextAnnouncement() {
      holdNext.set(true);
    }

    private void awaitHeldAnnouncement() throws InterruptedException {
      assertThat(held.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    }

    private void releaseHeldAnnouncement() {
      released.countDown();
    }

    private void awaitRelease() {
      try {
        assertThat(released.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
