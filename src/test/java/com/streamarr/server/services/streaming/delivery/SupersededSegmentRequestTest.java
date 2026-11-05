package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Superseded Segment Request Tests")
class SupersededSegmentRequestTest {

  private static final String VARIANT = "480p";
  private static final int RACE_ROUNDS = 25;
  private static final Duration STALL_THRESHOLD = Duration.ofMinutes(10);

  private final List<UUID> sessionIds = new ArrayList<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private AdvanceableSystemClock clock;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private SegmentDeliveryCoordinator coordinator;

  @BeforeEach
  void setUp() {
    useSegmentDuration(Duration.ofSeconds(6));
  }

  // Ending each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() throws InterruptedException {
    sessionIds.forEach(sessionId -> {
      runtimeRegistry.remove(reg(sessionId));
      coordinator.wakeHeldRequests(reg(sessionId));
    });
    requests.shutdownNow();
    assertThat(requests.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  // The relocation gap is 24 s: 4 media segments at 6 s segments, and 2 at 12 s segments.
  private void useSegmentDuration(Duration segmentDuration) {
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    clock = new AdvanceableSystemClock();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    // Each round's stream session keeps its job attempt until the test ends.
                    .targetSegmentDuration(segmentDuration)
                    .producerStallThreshold(STALL_THRESHOLD)
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(clock)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
  }

  // A ladder session whose first-listed variant, 480p, runs from segment 0.
  private StreamSession startedLadderSession() {
    var session = defaultLadderSessionBuilder().build();
    runtimeRegistry.register(session);
    sessionIds.add(session.getStreamSessionId());
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private CompletableFuture<SegmentDelivery> deliverAsync(UUID sessionId, int segmentIndex) {
    return CompletableFuture.supplyAsync(
        () -> coordinator.deliver(reg(sessionId), VARIANT, segmentName(segmentIndex)), requests);
  }

  // Returns once the request has looked at its variant and found no segment, so that it is held.
  private CompletableFuture<SegmentDelivery> heldDelivery(UUID sessionId, int segmentIndex) {
    var looks = transcodeExecutor.livenessChecks();
    var delivery = deliverAsync(sessionId, segmentIndex);
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
    return delivery;
  }

  // Returns once the request has restarted the variant at its segment.
  private CompletableFuture<SegmentDelivery> relocatingDelivery(UUID sessionId, int segmentIndex) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = deliverAsync(sessionId, segmentIndex);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  // Stores the media segment, credits it to the job attempt that runs the variant, then wakes the
  // requests held on the variant, as a worker's upload does.
  private void upload(UUID sessionId, int segmentIndex) {
    var segmentName = segmentName(segmentIndex);
    var publication =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(
                session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor));
    publication.ifPresent(upload -> reportProgressBefore(upload, lifecycle));
    segmentStore.addSegment(reg(sessionId), segmentName, new byte[] {1});
    publication.ifPresent(publications::onMediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(sessionId), VARIANT);
  }

  // Looks run one at a time under the session lock, so a second look after this call begins only
  // once the look running now, such as a relocating request's, has ended.
  private void awaitEndOfCurrentLook() {
    transcodeExecutor.awaitLivenessCheckCount(transcodeExecutor.livenessChecks() + 2);
  }

  // Ends the variant's job attempt and returns once a held request has started its replacement.
  private void endJobAttemptAndAwaitReplacement(UUID sessionId) {
    var replacements = transcodeExecutor.getStartedTargets().size();
    transcodeExecutor.markDead(sessionId, VARIANT);
    transcodeExecutor.awaitStartedTargetCount(replacements + 1);
  }

  // Lets the variant's job attempt go without progress past the stall threshold and returns once a
  // held request has started its replacement.
  private void stallJobAttemptAndAwaitReplacement() {
    var replacements = transcodeExecutor.getStartedTargets().size();
    clock.advance(STALL_THRESHOLD.plusSeconds(1));
    transcodeExecutor.awaitStartedTargetCount(replacements + 1);
  }

  private static String segmentName(int segmentIndex) {
    return VARIANT + "/segment" + segmentIndex + ".m4s";
  }

  private List<Integer> startSegments(UUID sessionId) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.registration().streamSessionId().equals(sessionId))
        .map(TranscodeRequest::startSequenceNumber)
        .toList();
  }

  private static int runningStartSegment(StreamSession session) {
    return session.getVariantHandle(VARIANT).orElseThrow().startSequenceNumber();
  }

  private static SegmentDelivery answer(CompletableFuture<SegmentDelivery> delivery)
      throws Exception {
    return delivery.get(5, TimeUnit.SECONDS);
  }

  // Wakes the variant's held requests without pause until closed, as a run of uploads and ended
  // job attempts does, so that every held request keeps looking at the variant. The waker yields
  // after each wake so that the held requests still run on a two-core runner.
  private AutoCloseable wakingContinuously(UUID sessionId) {
    var waking = new AtomicBoolean(true);
    var waker =
        Thread.ofPlatform()
            .daemon()
            .start(() -> {
              while (waking.get()) {
                transcodeExecutor.heldSegmentRequests().wakeVariant(reg(sessionId), VARIANT);
                Thread.yield();
              }
            });
    return () -> {
      waking.set(false);
      assertThat(waker.join(Duration.ofSeconds(5))).isTrue();
    };
  }

  @Test
  @DisplayName(
      "Should leave the variant at the newer request's segment when an older held request looks again after the newer request relocated the variant")
  void
      shouldLeaveTheVariantAtTheNewerRequestsSegmentWhenAnOlderHeldRequestLooksAgainAfterTheNewerRequestRelocatedTheVariant()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var older = heldDelivery(sessionId, 1);

    var newer = relocatingDelivery(sessionId, 100);

    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    upload(sessionId, 100);
    assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 100);
    assertThat(runningStartSegment(session)).isEqualTo(100);
  }

  @ParameterizedTest(name = "{0} s segments, relocation gap of {1} segments")
  @CsvSource({"6, 4", "12, 2"})
  @DisplayName(
      "Should cause no relocation from the older request once the newer request relocated the variant when held requests are woken without pause")
  void
      shouldCauseNoRelocationFromTheOlderRequestOnceTheNewerRequestRelocatedTheVariantWhenHeldRequestsAreWokenWithoutPause(
          int segmentSeconds, int gapSegments) throws Exception {
    useSegmentDuration(Duration.ofSeconds(segmentSeconds));
    var newerSegment = 1 + gapSegments + 1;

    for (var round = 0; round < RACE_ROUNDS; round++) {
      var session = startedLadderSession();
      var sessionId = session.getStreamSessionId();
      var older = heldDelivery(sessionId, 1);

      try (var _ = wakingContinuously(sessionId)) {
        var newer = deliverAsync(sessionId, newerSegment);

        assertThat(answer(older)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        upload(sessionId, newerSegment);
        assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
      }

      assertThat(startSegments(sessionId)).containsExactly(0, newerSegment);
      assertThat(runningStartSegment(session)).isEqualTo(newerSegment);
    }
  }

  @Test
  @DisplayName(
      "Should relocate the variant once for each newer request when seeks alternate between two segments while held requests are woken without pause")
  void
      shouldRelocateTheVariantOnceForEachNewerRequestWhenSeeksAlternateBetweenTwoSegmentsWhileHeldRequestsAreWokenWithoutPause()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var newest = heldDelivery(sessionId, 1);

    // Each newer request moves the variant away from the request before it, which then ends.
    try (var _ = wakingContinuously(sessionId)) {
      for (var seek : List.of(100, 1, 100)) {
        var superseded = newest;
        newest = relocatingDelivery(sessionId, seek);

        assertThat(answer(superseded)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      }
    }

    upload(sessionId, 100);
    assertThat(answer(newest)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 100, 1, 100);
  }

  @Test
  @DisplayName(
      "Should relocate the variant backward when a newer request asks for a segment before the job attempt's first segment")
  void
      shouldRelocateTheVariantBackwardWhenANewerRequestAsksForASegmentBeforeTheJobAttemptsFirstSegment()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var seek = relocatingDelivery(sessionId, 100);
    upload(sessionId, 100);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);

    var seekBack = relocatingDelivery(sessionId, 20);

    upload(sessionId, 20);
    assertThat(answer(seekBack)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 100, 20);
    assertThat(runningStartSegment(session)).isEqualTo(20);
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at the newer request's segment when the newer request's relocation stops the job attempt and its new job attempt fails to start")
  void
      shouldReplaceTheJobAttemptAtTheNewerRequestsSegmentWhenTheNewerRequestsRelocationStopsTheJobAttemptAndItsNewJobAttemptFailsToStart()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var older = relocatingDelivery(sessionId, 100);
    transcodeExecutor.failUntargetedStarts();
    var replacements = transcodeExecutor.getStartedTargets().size();

    var newer = deliverAsync(sessionId, 300);

    transcodeExecutor.awaitStartedTargetCount(replacements + 1);
    upload(sessionId, 300);
    assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 100, 300);
    assertThat(runningStartSegment(session)).isEqualTo(300);
  }

  @Test
  @DisplayName(
      "Should answer an older held request with its segment when the job attempt that a newer request started produces that segment")
  void
      shouldAnswerAnOlderHeldRequestWithItsSegmentWhenTheJobAttemptThatANewerRequestStartedProducesThatSegment()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var older = relocatingDelivery(sessionId, 101);

    var newer = relocatingDelivery(sessionId, 100);

    upload(sessionId, 100);
    assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
    upload(sessionId, 101);
    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 101, 100);
  }

  @Test
  @DisplayName(
      "Should answer an older held request with its segment from a replacement when the job attempt that a newer request started dies after producing the newer request's segment")
  void
      shouldAnswerAnOlderHeldRequestWithItsSegmentFromAReplacementWhenTheJobAttemptThatANewerRequestStartedDiesAfterProducingTheNewerRequestsSegment()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var older = relocatingDelivery(sessionId, 101);
    var newer = relocatingDelivery(sessionId, 100);
    upload(sessionId, 100);
    assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);

    endJobAttemptAndAwaitReplacement(sessionId);

    upload(sessionId, 101);
    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startSegments(sessionId)).containsExactly(0, 101, 100, 101);
  }

  @Test
  @DisplayName(
      "Should answer both held requests when the job attempt that the newer request started dies before producing either segment")
  void
      shouldAnswerBothHeldRequestsWhenTheJobAttemptThatTheNewerRequestStartedDiesBeforeProducingEitherSegment()
          throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var session = startedLadderSession();
      var sessionId = session.getStreamSessionId();
      var older = relocatingDelivery(sessionId, 101);
      var newer = relocatingDelivery(sessionId, 100);

      // Either request may look first once the job attempt ends.
      try (var _ = wakingContinuously(sessionId)) {
        awaitEndOfCurrentLook();
        endJobAttemptAndAwaitReplacement(sessionId);

        upload(sessionId, 100);
        upload(sessionId, 101);
        assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(answer(older)).isInstanceOf(SegmentDelivery.Ready.class);
      }

      assertThat(startSegments(sessionId)).containsExactly(0, 101, 100, 100);
    }
  }

  @Test
  @DisplayName(
      "Should answer both held requests when the job attempt producing their consecutive segments dies")
  void shouldAnswerBothHeldRequestsWhenTheJobAttemptProducingTheirConsecutiveSegmentsDies()
      throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var session = startedLadderSession();
      var sessionId = session.getStreamSessionId();
      for (var produced = 0; produced < 5; produced++) {
        upload(sessionId, produced);
      }

      var older = heldDelivery(sessionId, 5);
      var newer = heldDelivery(sessionId, 6);

      // Either request may look first once the job attempt ends.
      try (var _ = wakingContinuously(sessionId)) {
        awaitEndOfCurrentLook();
        endJobAttemptAndAwaitReplacement(sessionId);

        // A replacement at segment 6 leaves segment 5 to a relocation by the older request.
        await().atMost(Duration.ofSeconds(5)).until(() -> runningStartSegment(session) == 5);
        upload(sessionId, 5);
        upload(sessionId, 6);
        assertThat(answer(older)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
      }

      assertThat(startSegments(sessionId)).isIn(List.of(0, 5), List.of(0, 6, 5));
    }
  }

  @Test
  @DisplayName(
      "Should answer both superseded held requests when the job attempt that a newer request started dies after producing only the newer request's segment")
  void
      shouldAnswerBothSupersededHeldRequestsWhenTheJobAttemptThatANewerRequestStartedDiesAfterProducingOnlyTheNewerRequestsSegment()
          throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var session = startedLadderSession();
      var sessionId = session.getStreamSessionId();
      var first = relocatingDelivery(sessionId, 101);
      var second = heldDelivery(sessionId, 102);
      var seek = relocatingDelivery(sessionId, 100);
      upload(sessionId, 100);
      assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);

      // Either held request may look first once the job attempt ends.
      try (var _ = wakingContinuously(sessionId)) {
        awaitEndOfCurrentLook();
        endJobAttemptAndAwaitReplacement(sessionId);

        upload(sessionId, 101);
        upload(sessionId, 102);
        assertThat(answer(first)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(answer(second)).isInstanceOf(SegmentDelivery.Ready.class);
      }

      assertThat(startSegments(sessionId)).containsExactly(0, 101, 100, 101);
    }
  }

  @Test
  @DisplayName(
      "Should answer both superseded held requests when the job attempt that a newer request started stalls after producing only the newer request's segment")
  void
      shouldAnswerBothSupersededHeldRequestsWhenTheJobAttemptThatANewerRequestStartedStallsAfterProducingOnlyTheNewerRequestsSegment()
          throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var session = startedLadderSession();
      var sessionId = session.getStreamSessionId();
      var first = relocatingDelivery(sessionId, 101);
      var second = heldDelivery(sessionId, 102);
      var seek = relocatingDelivery(sessionId, 100);
      upload(sessionId, 100);
      assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);

      // Either held request may look first once the job attempt counts as stalled.
      try (var _ = wakingContinuously(sessionId)) {
        awaitEndOfCurrentLook();
        stallJobAttemptAndAwaitReplacement();

        upload(sessionId, 101);
        upload(sessionId, 102);
        assertThat(answer(first)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(answer(second)).isInstanceOf(SegmentDelivery.Ready.class);
      }

      assertThat(startSegments(sessionId)).containsExactly(0, 101, 100, 101);
    }
  }
}
