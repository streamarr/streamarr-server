package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** With 6 s media segments, the relocation gap of 24 s is 4 media segments. */
@Tag("UnitTest")
@DisplayName("Relocation Tests")
class RelocationTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  // The variant that the multivariant playlist lists first, and one that the player switches to.
  private static final String PLAYED = "480p";
  private static final String SWITCHED = "1080p";

  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private SwitchRefusingExecutor transcodeExecutor;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private SegmentDeliveryCoordinator coordinator;
  private StreamSession session;

  @BeforeEach
  void playFromTheStart() {
    transcodeExecutor = new SwitchRefusingExecutor();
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
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    session = defaultLadderSessionBuilder().build();
    runtimeRegistry.save(session);
    lifecycle.startFirstListedVariant(session);
  }

  @AfterEach
  void endHeldRequests() {
    requests.forEach(BoundedTask::close);
  }

  @Test
  @DisplayName(
      "Should relocate the variant to the requested media segment when it lies right before the"
          + " start of the running job attempt")
  void shouldRelocateTheVariantWhenTheRequestLiesRightBeforeTheStartOfTheRunningJobAttempt()
      throws Exception {
    seekTo(100);

    var request = heldRequest(PLAYED, 99);

    assertThat(startsOf(PLAYED)).containsExactly(0, 100, 99);
    upload(PLAYED, 99);
    assertThat(answer(request)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should relocate the variant to the requested media segment when it lies more than the"
          + " relocation gap ahead of the running job attempt's output")
  void shouldRelocateTheVariantWhenTheRequestLiesMoreThanTheRelocationGapAheadOfTheOutput()
      throws Exception {
    uploadThrough(PLAYED, 0, 2);

    var request = heldRequest(PLAYED, 7);

    assertThat(startsOf(PLAYED)).containsExactly(0, 7);
    upload(PLAYED, 7);
    assertThat(answer(request)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should wait for the running job attempt when the requested media segment lies one relocation"
          + " gap ahead of its output")
  void shouldWaitForTheRunningJobAttemptWhenTheRequestLiesOneRelocationGapAheadOfItsOutput()
      throws Exception {
    uploadThrough(PLAYED, 0, 2);

    var request = heldRequest(PLAYED, 6);

    assertThat(startsOf(PLAYED)).containsExactly(0);
    upload(PLAYED, 6);
    assertThat(answer(request)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // The job attempt at segment 0 uploads segment 52 while the job attempt at segment 50 runs.
  @Test
  @DisplayName(
      "Should relocate the variant when an upload that ended after the last relocation stored the"
          + " media segment one relocation gap before the request for an earlier job attempt")
  void shouldRelocateTheVariantWhenALateUploadOfAnEarlierJobAttemptStoredTheMediaSegmentBefore()
      throws Exception {
    var lateUpload = uploadByTheRunningJobAttempt(PLAYED, 52);
    seekTo(50);
    finish(lateUpload);

    var request = heldRequest(PLAYED, 56);

    assertThat(startsOf(PLAYED)).containsExactly(0, 50, 56);
    upload(PLAYED, 56);
    assertThat(answer(request)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // A deletion that failed can leave such a file.
  @Test
  @DisplayName(
      "Should relocate the variant when the media segment one relocation gap before the request"
          + " exists although no job attempt stored it")
  void shouldRelocateTheVariantWhenNoJobAttemptStoredTheExistingMediaSegmentBefore()
      throws Exception {
    segmentStore.addSegment(session.getRegistration(), storedName(PLAYED, 3), new byte[] {1});

    var request = heldRequest(PLAYED, 7);

    assertThat(startsOf(PLAYED)).containsExactly(0, 7);
    upload(PLAYED, 7);
    assertThat(answer(request)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // Request 106 arrives before the seek to 100, so once it needed a relocation, the newer seek
  // would end it. The job attempt at 100 stored 102, one relocation gap before 106, and stopped
  // for a switch that a worker then refused once more.
  @Test
  @DisplayName(
      "Should still count the media segments of the stopped job attempt when a refused switch kept"
          + " its variant")
  void shouldStillCountTheMediaSegmentsOfTheStoppedJobAttemptWhenARefusedSwitchKeptItsVariant()
      throws Exception {
    segmentStore.holdReads(Set.of(storedName(PLAYED, 106)));
    var older = request(PLAYED, 106);
    segmentStore.awaitHeldReaders(1);
    seekTo(100);
    uploadThrough(PLAYED, 101, 102);
    transcodeExecutor.refuseTheSwitchUntilTheThirdStart();
    heldRequest(SWITCHED, 103);
    assertThat(startsOf(SWITCHED)).containsExactly(103);
    assertThat(session.getVariantHandles()).containsOnlyKeys(PLAYED, SWITCHED);

    segmentStore.releaseReads(1);
    awaitHeld(older);
    upload(PLAYED, 106);

    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // The player asks for the media segment and gets it from the job attempt that starts there.
  private void seekTo(int segmentIndex) throws Exception {
    var seek = heldRequest(PLAYED, segmentIndex);
    upload(PLAYED, segmentIndex);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // Returns once the request waits for its media segment, so any relocation for it has ended.
  private BoundedTask<SegmentDelivery> heldRequest(String variantLabel, int segmentIndex) {
    var request = request(variantLabel, segmentIndex);
    awaitHeld(request);
    return request;
  }

  private BoundedTask<SegmentDelivery> request(String variantLabel, int segmentIndex) {
    var request =
        BoundedTask.start(() ->
            coordinator.deliver(
                session.getRegistration(), variantLabel, storedName(variantLabel, segmentIndex)));
    requests.add(request);
    return request;
  }

  private static void awaitHeld(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() -> request.isAwaitingALatchWithDeadline() || request.isDone());
    assertThat(request.isDone()).as("The request waits for its media segment").isFalse();
  }

  private static SegmentDelivery answer(BoundedTask<SegmentDelivery> request) throws Exception {
    return request.await(BOUND);
  }

  private void uploadThrough(String variantLabel, int first, int last) {
    for (var index = first; index <= last; index++) {
      upload(variantLabel, index);
    }
  }

  private void upload(String variantLabel, int segmentIndex) {
    finish(uploadByTheRunningJobAttempt(variantLabel, segmentIndex));
  }

  private MediaSegmentPublishedEvent uploadByTheRunningJobAttempt(
      String variantLabel, int segmentIndex) {
    return publishedByRunningJobAttempt(
            session, storedName(variantLabel, segmentIndex), transcodeExecutor)
        .orElseThrow();
  }

  // Stores the media segment, credits it, then wakes the variant's held requests, as the end of a
  // worker's upload does.
  private void finish(MediaSegmentPublishedEvent upload) {
    var variantLabel = upload.variantLabel();
    segmentStore.addSegment(
        session.getRegistration(), storedName(variantLabel, upload.segmentIndex()), new byte[] {1});
    publications.onMediaSegmentPublished(upload);
    transcodeExecutor.heldSegmentRequests().wakeVariant(session.getRegistration(), variantLabel);
  }

  private static String storedName(String variantLabel, int segmentIndex) {
    return variantLabel + "/segment" + segmentIndex + ".m4s";
  }

  private List<Integer> startsOf(String variantLabel) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.variantLabel().equals(variantLabel))
        .map(TranscodeRequest::startSequenceNumber)
        .toList();
  }

  /**
   * Changes how many job slots the workers have right before each start of the switched variant.
   */
  private static final class SwitchRefusingExecutor extends FakeTranscodeExecutor {

    private final Queue<Integer> jobSlots = new ArrayDeque<>();

    // The played variant takes the only job slot. Once it stops, another viewer takes the slot,
    // and then two job slots become free.
    private void refuseTheSwitchUntilTheThirdStart() {
      jobSlots.addAll(List.of(1, 0, 2));
      limitJobSlots(1);
    }

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      if (request.variantLabel().equals(SWITCHED) && !jobSlots.isEmpty()) {
        limitJobSlots(jobSlots.remove());
      }

      return super.start(request);
    }
  }
}
