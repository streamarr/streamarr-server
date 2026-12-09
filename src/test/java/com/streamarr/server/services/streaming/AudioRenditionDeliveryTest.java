package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Delivery Tests")
class AudioRenditionDeliveryTest {

  private static final String FIRST_LISTED_VARIANT = "480p";
  private static final String OTHER_VARIANT = "720p";
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final int RACE_ROUNDS = 25;
  private static final Duration STALL_THRESHOLD = Duration.ofMinutes(10);

  private final List<UUID> sessionIds = new ArrayList<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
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
                    // Each round's stream session keeps its job attempts until the test ends.
                    .maxConcurrentTranscodes(RACE_ROUNDS * 2)
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(STALL_THRESHOLD)
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
  }

  // Destroying each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() throws InterruptedException {
    sessionIds.forEach(
        sessionId -> {
          runtimeRegistry.removeById(sessionId);
          coordinator.forgetSession(sessionId);
        });
    requests.shutdownNow();
    assertThat(requests.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  // A ladder session whose audio tracks 1 and 2 are audio renditions, and whose first-listed
  // variant, 480p, runs from segment 0.
  private UUID startedRenditionsSession() {
    var session =
        defaultLadderSessionBuilder()
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build())
            .build();
    runtimeRegistry.save(session);
    sessionIds.add(session.getSessionId());
    lifecycle.startFirstListedVariant(session);
    return session.getSessionId();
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

  private CompletableFuture<SegmentDelivery> audioAsync(
      UUID sessionId, int streamIndex, String segmentName) {
    return CompletableFuture.supplyAsync(
        () -> coordinator.deliverAudioRendition(sessionId, streamIndex, segmentName), requests);
  }

  private CompletableFuture<SegmentDelivery> videoAsync(
      UUID sessionId, String variantLabel, int segmentIndex) {
    return CompletableFuture.supplyAsync(
        () -> coordinator.deliver(sessionId, variantLabel, videoName(variantLabel, segmentIndex)),
        requests);
  }

  // Returns once the request has looked at the requested variant's job attempt and found no
  // segment, so that it is held.
  private CompletableFuture<SegmentDelivery> heldAudio(
      UUID sessionId, int streamIndex, String segmentName) {
    var looks = transcodeExecutor.livenessChecks();
    var delivery = audioAsync(sessionId, streamIndex, segmentName);
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
    return delivery;
  }

  private CompletableFuture<SegmentDelivery> relocatingAudio(
      UUID sessionId, int streamIndex, String segmentName) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = audioAsync(sessionId, streamIndex, segmentName);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private CompletableFuture<SegmentDelivery> startingVideo(
      UUID sessionId, String variantLabel, int segmentIndex) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = videoAsync(sessionId, variantLabel, segmentIndex);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private void storeRendition(UUID sessionId, int streamIndex, String segmentName) {
    segmentStore.addSegment(
        sessionId,
        "audio/%d/%s".formatted(streamIndex, segmentName),
        renditionBytes(streamIndex, segmentName));
  }

  // Stores the rendition's segment, then wakes the requests held on the rendition, as a job
  // attempt's upload does.
  private void uploadRendition(UUID sessionId, int streamIndex, String segmentName) {
    storeRendition(sessionId, streamIndex, segmentName);
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(sessionId, streamIndex);
  }

  // Stores the video segment, credits it to the job attempt that runs the variant, then wakes the
  // requests held on the variant, as a worker's upload does.
  private void uploadVideo(UUID sessionId, String variantLabel, int segmentIndex) {
    var segmentName = videoName(variantLabel, segmentIndex);
    segmentStore.addSegment(sessionId, segmentName, new byte[] {1});
    runtimeRegistry
        .findById(sessionId)
        .flatMap(session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor))
        .ifPresent(lifecycle::mediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(sessionId, variantLabel);
  }

  private static String videoName(String variantLabel, int segmentIndex) {
    return "%s/segment%d.m4s".formatted(variantLabel, segmentIndex);
  }

  private static byte[] renditionBytes(int streamIndex, String segmentName) {
    return "track %d %s".formatted(streamIndex, segmentName).getBytes();
  }

  private List<String> starts(UUID sessionId) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.sessionId().equals(sessionId))
        .map(AudioRenditionDeliveryTest::variantAndStart)
        .toList();
  }

  private static String variantAndStart(TranscodeRequest request) {
    return request.variantLabel() + "@" + request.startSequenceNumber();
  }

  private static SegmentDelivery answer(CompletableFuture<SegmentDelivery> delivery)
      throws Exception {
    return delivery.get(5, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName(
      "Should serve each audio rendition's stored segment and start no job attempt when the player"
          + " switches between the renditions")
  void shouldServeEachAudioRenditionsStoredSegmentAndStartNoJobAttemptWhenThePlayerSwitches() {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, DEFAULT_TRACK, "segment3.m4s");
    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");

    var defaultTrack = coordinator.deliverAudioRendition(sessionId, DEFAULT_TRACK, "segment3.m4s");
    var otherTrack = coordinator.deliverAudioRendition(sessionId, OTHER_TRACK, "segment3.m4s");

    assertThat(StoredSegments.bytes(defaultTrack)).isEqualTo("track 1 segment3.m4s".getBytes());
    assertThat(StoredSegments.bytes(otherTrack)).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @ParameterizedTest
  @ValueSource(strings = {"init.mp4", "segment1.m4s"})
  @DisplayName(
      "Should hold an audio rendition's request until a job attempt stores its segment when the"
          + " requested variant's job attempt will write it")
  void shouldHoldAnAudioRenditionsRequestUntilItsSegmentIsStoredWhenTheRunningAttemptWillWriteIt(
      String segmentName) throws Exception {
    var sessionId = startedRenditionsSession();
    var delivery = heldAudio(sessionId, OTHER_TRACK, segmentName);

    uploadRendition(sessionId, OTHER_TRACK, segmentName);

    assertThat(StoredSegments.bytes(answer(delivery)))
        .isEqualTo(("track 2 " + segmentName).getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @Test
  @DisplayName(
      "Should relocate the first-listed variant to an audio rendition's segment far ahead of its"
          + " job attempt when the player has requested no video segment")
  void shouldRelocateTheFirstListedVariantToAFarAudioSegmentWhenThePlayerRequestedNoVideoSegment()
      throws Exception {
    var sessionId = startedRenditionsSession();

    var delivery = relocatingAudio(sessionId, OTHER_TRACK, "segment100.m4s");
    uploadRendition(sessionId, OTHER_TRACK, "segment100.m4s");

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  @Test
  @DisplayName(
      "Should relocate the variant of the newest video segment request, and no other variant, when"
          + " an audio rendition's segment lies far ahead of that variant's job attempt")
  void shouldRelocateTheVariantOfTheNewestVideoRequestWhenAnAudioSegmentLiesFarAheadOfItsAttempt()
      throws Exception {
    var sessionId = startedRenditionsSession();
    startingVideo(sessionId, OTHER_VARIANT, 0);

    var delivery = relocatingAudio(sessionId, OTHER_TRACK, "segment100.m4s");
    uploadRendition(sessionId, OTHER_TRACK, "segment100.m4s");

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "720p@0", "720p@100");
  }

  // A player that seeks can fetch the audio segment before the video segment it seeked to (#503).
  @Test
  @DisplayName(
      "Should relocate the requested variant to the segment just before its job attempt's first"
          + " segment when an audio rendition requests that segment")
  void shouldRelocateTheRequestedVariantToTheSegmentJustBeforeItsAttemptsFirstWhenAudioRequestsIt()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var seek = startingVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);

    var delivery = relocatingAudio(sessionId, OTHER_TRACK, "segment99.m4s");
    uploadRendition(sessionId, OTHER_TRACK, "segment99.m4s");

    assertThat(StoredSegments.bytes(answer(delivery)))
        .isEqualTo("track 2 segment99.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100", "480p@99");
  }

  @Test
  @DisplayName(
      "Should stop no video variant when an audio rendition's segment is served while the player"
          + " switches to another variant")
  void shouldStopNoVideoVariantWhenAnAudioRenditionsSegmentIsServedWhileThePlayerSwitchesVariants()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    assertThat(coordinator.deliver(sessionId, FIRST_LISTED_VARIANT, "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    startingVideo(sessionId, OTHER_VARIANT, 1);
    assertThat(transcodeExecutor.isRunning(sessionId, FIRST_LISTED_VARIANT)).isTrue();
    storeRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    var delivery = coordinator.deliverAudioRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(sessionId, FIRST_LISTED_VARIANT)).isTrue();
    assertThat(transcodeExecutor.isRunning(sessionId, OTHER_VARIANT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should replace the requested variant's job attempt and serve a held audio rendition's"
          + " segment when that job attempt dies")
  void shouldReplaceTheRequestedVariantsJobAttemptAndServeAHeldAudioSegmentWhenThatAttemptDies()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var delivery = heldAudio(sessionId, OTHER_TRACK, "segment1.m4s");
    var replacements = transcodeExecutor.getStartedTargets().size();

    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    transcodeExecutor.awaitStartedTargetCount(replacements + 1);
    uploadRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should end an older held audio rendition request as unrecoverable when a newer video"
          + " request relocated the variant past its segment")
  void shouldEndAnOlderHeldAudioRequestAsUnrecoverableWhenANewerVideoRequestRelocatedTheVariant()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var older = relocatingAudio(sessionId, OTHER_TRACK, "segment50.m4s");

    var newer = startingVideo(sessionId, FIRST_LISTED_VARIANT, 200);
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(sessionId, OTHER_TRACK);

    assertThat(answer(older)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 200);
    assertThat(answer(newer)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@50", "480p@200");
  }

  @Test
  @DisplayName(
      "Should answer that the stream session holds no such segment, and start no job attempt, when"
          + " an audio rendition's segment lies past the advertised segments")
  void shouldAnswerSessionEndedAndStartNoJobAttemptWhenAnAudioSegmentLiesPastTheAdvertisedOnes() {
    var sessionId = startedRenditionsSession();

    var delivery = coordinator.deliverAudioRendition(sessionId, OTHER_TRACK, "segment999999.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @Test
  @DisplayName(
      "Should relocate the requested variant once when an audio rendition's request and a video"
          + " request for the same far segment race")
  void shouldRelocateTheRequestedVariantOnceWhenAnAudioAndAVideoRequestForOneFarSegmentRace()
      throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var sessionId = startedRenditionsSession();
      var started = transcodeExecutor.getStartedRequests().size();
      segmentStore.holdReads(Set.of("480p/segment100.m4s", "audio/2/segment100.m4s"));

      var video = videoAsync(sessionId, FIRST_LISTED_VARIANT, 100);
      var audio = audioAsync(sessionId, OTHER_TRACK, "segment100.m4s");
      // Both requests find no segment before either recovers, so both recover the variant at once.
      segmentStore.awaitHeldReaders(2);
      segmentStore.releaseReads(2);
      transcodeExecutor.awaitStartedRequestCount(started + 1);
      uploadVideo(sessionId, FIRST_LISTED_VARIANT, 100);
      uploadRendition(sessionId, OTHER_TRACK, "segment100.m4s");

      assertThat(answer(video)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(answer(audio)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
    }
  }
}
