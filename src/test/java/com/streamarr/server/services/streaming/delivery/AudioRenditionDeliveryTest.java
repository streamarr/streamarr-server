package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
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
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(STALL_THRESHOLD)
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .eventPublisher(events)
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
  }

  // Ending each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() {
    sessionIds.forEach(sessionId -> {
      runtimeRegistry.remove(reg(sessionId));
      coordinator.wakeHeldRequests(reg(sessionId));
    });
    requests.forEach(BoundedTask::close);
  }

  // The first-listed variant, 480p, runs from segment 0.
  private UUID startedRenditionsSession() {
    return startedRenditionsSession("480p");
  }

  // A ladder session whose audio tracks 1 and 2 are audio renditions, and whose variant with this
  // label runs from segment 0.
  private UUID startedRenditionsSession(String variantLabel) {
    var session =
        defaultLadderSessionBuilder()
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build())
            .build();
    runtimeRegistry.register(session);
    sessionIds.add(session.getStreamSessionId());
    lifecycle.startListedVariant(session, variantLabel);
    return session.getStreamSessionId();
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

  private BoundedTask<SegmentDelivery> audioAsync(
      UUID sessionId, int streamIndex, String segmentName) {
    return inFlight(
        () -> coordinator.deliverAudioRendition(reg(sessionId), streamIndex, segmentName));
  }

  private BoundedTask<SegmentDelivery> videoAsync(
      UUID sessionId, String variantLabel, int segmentIndex) {
    return inFlight(() ->
        coordinator.deliver(reg(sessionId), variantLabel, videoName(variantLabel, segmentIndex)));
  }

  private BoundedTask<SegmentDelivery> inFlight(Callable<SegmentDelivery> request) {
    var task = BoundedTask.start(request);
    requests.add(task);
    return task;
  }

  // Returns once the request has looked at the requested variant's job attempt and found no
  // segment, so that it is held.
  private BoundedTask<SegmentDelivery> heldAudio(
      UUID sessionId, int streamIndex, String segmentName) {
    var looks = transcodeExecutor.livenessChecks();
    var delivery = audioAsync(sessionId, streamIndex, segmentName);
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
    return delivery;
  }

  private BoundedTask<SegmentDelivery> relocatingAudio(
      UUID sessionId, int streamIndex, String segmentName) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = audioAsync(sessionId, streamIndex, segmentName);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private BoundedTask<SegmentDelivery> startingVideo(
      UUID sessionId, String variantLabel, int segmentIndex) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = videoAsync(sessionId, variantLabel, segmentIndex);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private BoundedTask<SegmentDelivery> heldVideo(
      UUID sessionId, String variantLabel, int segmentIndex) {
    var looks = transcodeExecutor.livenessChecks(sessionId, variantLabel);
    var delivery = videoAsync(sessionId, variantLabel, segmentIndex);
    transcodeExecutor.awaitLivenessCheckCount(sessionId, variantLabel, looks + 1);
    return delivery;
  }

  private void storeBothRenditions(UUID sessionId, int firstSegment, int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      storeRendition(sessionId, DEFAULT_TRACK, "segment%d.m4s".formatted(index));
      storeRendition(sessionId, OTHER_TRACK, "segment%d.m4s".formatted(index));
    }
  }

  private void storeRendition(UUID sessionId, int streamIndex, String segmentName) {
    segmentStore.addSegment(
        reg(sessionId),
        "audio/%d/%s".formatted(streamIndex, segmentName),
        renditionBytes(streamIndex, segmentName));
  }

  // Stores the rendition's segment, then wakes the requests held on the rendition, as a job
  // attempt's upload does.
  private void uploadRendition(UUID sessionId, int streamIndex, String segmentName) {
    storeRendition(sessionId, streamIndex, segmentName);
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), streamIndex);
  }

  // Stores the video segment, credits it to the job attempt that runs the variant, then wakes the
  // requests held on the variant, as a worker's upload does.
  private void uploadVideo(UUID sessionId, String variantLabel, int segmentIndex) {
    var segmentName = videoName(variantLabel, segmentIndex);
    var publication =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(
                session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor));
    publication.ifPresent(upload -> reportProgressBefore(upload, lifecycle));
    segmentStore.addSegment(reg(sessionId), segmentName, new byte[] {1});
    publication.ifPresent(publications::onMediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(sessionId), variantLabel);
  }

  private static String videoName(String variantLabel, int segmentIndex) {
    return "%s/segment%d.m4s".formatted(variantLabel, segmentIndex);
  }

  private static byte[] renditionBytes(int streamIndex, String segmentName) {
    return "track %d %s".formatted(streamIndex, segmentName).getBytes();
  }

  private List<String> starts(UUID sessionId) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.registration().streamSessionId().equals(sessionId))
        .map(AudioRenditionDeliveryTest::variantAndStart)
        .toList();
  }

  private static String variantAndStart(TranscodeRequest request) {
    return request.variantLabel() + "@" + request.startSequenceNumber();
  }

  private static SegmentDelivery answer(BoundedTask<SegmentDelivery> delivery) throws Exception {
    return delivery.await(Duration.ofSeconds(5));
  }

  @Test
  @DisplayName(
      "Should answer an audio rendition's request as cancelled at once when the server already shuts"
          + " down")
  void shouldAnswerAnAudioRenditionsRequestAsCancelledAtOnceWhenTheServerAlreadyShutsDown()
      throws Exception {
    var sessionId = startedRenditionsSession();
    transcodeExecutor.heldSegmentRequests().wakeEveryRequestForShutdown();

    assertThat(answer(audioAsync(sessionId, OTHER_TRACK, "segment1.m4s")))
        .isEqualTo(new SegmentDelivery.Cancelled());
  }

  @Test
  @DisplayName(
      "Should answer a held audio rendition's request as cancelled when the shutdown wakes it after"
          + " a job attempt stored its segment and before the upload woke it")
  void shouldAnswerAHeldAudioRenditionsRequestAsCancelledWhenTheShutdownWakesItBeforeTheUpload()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var delivery = heldAudio(sessionId, OTHER_TRACK, "segment1.m4s");
    awaitQuiescent(delivery);
    storeRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    transcodeExecutor.heldSegmentRequests().wakeEveryRequestForShutdown();

    assertThat(answer(delivery)).isEqualTo(new SegmentDelivery.Cancelled());
  }

  @Test
  @DisplayName(
      "Should serve each audio rendition's stored segment and start no job attempt when the player"
          + " switches between the renditions")
  void shouldServeEachAudioRenditionsStoredSegmentAndStartNoJobAttemptWhenThePlayerSwitches() {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, DEFAULT_TRACK, "segment3.m4s");
    storeRendition(sessionId, OTHER_TRACK, "segment3.m4s");

    var defaultTrack =
        coordinator.deliverAudioRendition(reg(sessionId), DEFAULT_TRACK, "segment3.m4s");
    var otherTrack = coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment3.m4s");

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

  // The upload budget left the first-listed 480p out, so creation started 360p (ADR 0104).
  @Test
  @DisplayName(
      "Should relocate the variant that creation started under the upload budget, and start no other"
          + " variant, when an audio rendition's segment lies far ahead of its job attempt and the"
          + " player has requested no video segment")
  void shouldRelocateTheVariantThatTheBudgetStartedWhenAudioLiesFarAheadBeforeAnyVideoRequest()
      throws Exception {
    var sessionId = startedRenditionsSession("360p");

    var delivery = relocatingAudio(sessionId, OTHER_TRACK, "segment100.m4s");
    uploadRendition(sessionId, OTHER_TRACK, "segment100.m4s");

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("360p@0", "360p@100");
  }

  @Test
  @DisplayName(
      "Should resume the variant that creation started under the upload budget, and start no other"
          + " variant, when an audio rendition's request follows a suspension and the player has"
          + " requested no video segment")
  void shouldResumeTheVariantThatTheBudgetStartedWhenAudioFollowsASuspensionBeforeAnyVideoRequest()
      throws Exception {
    var sessionId = startedRenditionsSession("360p");
    lifecycle.suspendIfLastAccessedBefore(reg(sessionId), Instant.MAX);

    var delivery = relocatingAudio(sessionId, OTHER_TRACK, "segment1.m4s");
    uploadRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("360p@0", "360p@1");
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
  void
      shouldStopNoVideoVariantWhenAnAudioRenditionsSegmentIsServedWhileThePlayerSwitchesVariants() {
    var sessionId = startedRenditionsSession();
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    assertThat(coordinator.deliver(reg(sessionId), FIRST_LISTED_VARIANT, "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    startingVideo(sessionId, OTHER_VARIANT, 1);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isTrue();
    storeRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    var delivery = coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isTrue();
    assertThat(transcodeExecutor.isRunning(reg(sessionId), OTHER_VARIANT)).isTrue();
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
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), OTHER_TRACK);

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

    var delivery =
        coordinator.deliverAudioRendition(reg(sessionId), OTHER_TRACK, "segment999999.m4s");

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
      // No segment is stored until both requests have found theirs missing.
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

  @Test
  @DisplayName(
      "Should serve a held audio rendition's segment through the variant the player switched to"
          + " when the switch stopped the variant that the request arrived with")
  void shouldServeAHeldAudioSegmentThroughTheNewVariantWhenTheSwitchStoppedTheVariantItArrivedWith()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var audio = heldAudio(sessionId, OTHER_TRACK, "segment1.m4s");
    var video = startingVideo(sessionId, OTHER_VARIANT, 0);
    uploadVideo(sessionId, OTHER_VARIANT, 0);
    assertThat(answer(video)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isFalse();

    uploadRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    assertThat(StoredSegments.bytes(answer(audio))).isEqualTo("track 2 segment1.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "720p@0");
  }

  @Test
  @DisplayName(
      "Should serve an audio rendition's segment through the new variant when the player's switch"
          + " stops the variant that the request resolved before it looked")
  void shouldServeAnAudioSegmentThroughTheNewVariantWhenTheSwitchStopsTheVariantItResolvedFirst()
      throws Exception {
    var sessionId = startedRenditionsSession();
    segmentStore.holdReads(Set.of("audio/2/segment1.m4s"));
    var audio = audioAsync(sessionId, OTHER_TRACK, "segment1.m4s");
    segmentStore.awaitHeldReaders(1);
    var video = startingVideo(sessionId, OTHER_VARIANT, 0);
    uploadVideo(sessionId, OTHER_VARIANT, 0);
    assertThat(answer(video)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isFalse();
    var looks = transcodeExecutor.livenessChecks(sessionId, OTHER_VARIANT);

    segmentStore.releaseReads(1);
    await()
        .atMost(Duration.ofSeconds(5))
        .until(() ->
            audio.isDone() || transcodeExecutor.livenessChecks(sessionId, OTHER_VARIANT) > looks);
    uploadRendition(sessionId, OTHER_TRACK, "segment1.m4s");

    assertThat(StoredSegments.bytes(answer(audio))).isEqualTo("track 2 segment1.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "720p@0");
  }

  @Test
  @DisplayName(
      "Should leave the variant the player left unreplaced, and serve a held audio rendition's"
          + " segment through the variant it switched to, when the left variant's job attempt dies")
  void shouldLeaveALeftVariantUnreplacedAndServeAHeldAudioSegmentWhenTheLeftVariantsAttemptDies()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    assertThat(coordinator.deliver(reg(sessionId), FIRST_LISTED_VARIANT, "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var audio = heldAudio(sessionId, OTHER_TRACK, "segment1.m4s");
    var video = startingVideo(sessionId, OTHER_VARIANT, 1);
    transcodeExecutor.awaitLivenessCheckCount(sessionId, OTHER_VARIANT, 1);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isTrue();
    var looks = transcodeExecutor.livenessChecks(sessionId, OTHER_VARIANT);

    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    // Only the audio request wakes when 480p dies, so its next look is the only new one at 720p.
    transcodeExecutor.awaitLivenessCheckCount(sessionId, OTHER_VARIANT, looks + 1);
    uploadRendition(sessionId, OTHER_TRACK, "segment1.m4s");
    uploadVideo(sessionId, OTHER_VARIANT, 1);

    assertThat(StoredSegments.bytes(answer(audio))).isEqualTo("track 2 segment1.m4s".getBytes());
    assertThat(answer(video)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "720p@1");
  }

  @Test
  @DisplayName(
      "Should replace a dead job attempt from its variant's first missing video segment when an"
          + " audio rendition's request looked while later audio segments were stored")
  void shouldReplaceADeadAttemptFromTheFirstMissingVideoSegmentWhenAnAudioRequestLookedPastIt()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var seek = startingVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);
    storeBothRenditions(sessionId, 100, 102);
    var audio = heldAudio(sessionId, OTHER_TRACK, "segment103.m4s");
    var video = heldVideo(sessionId, FIRST_LISTED_VARIANT, 101);
    var started = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    transcodeExecutor.awaitStartedRequestCount(started + 1);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 101);
    uploadRendition(sessionId, OTHER_TRACK, "segment103.m4s");

    assertThat(answer(video)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(answer(audio)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100", "480p@101");
  }

  @Test
  @DisplayName(
      "Should replace a dead job attempt from an older held audio rendition's missing segment when"
          + " the variant's video segments are stored past it")
  void shouldReplaceADeadAttemptFromAnOlderHeldAudioSegmentWhenTheVideoSegmentsAreStoredPastIt()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var audio = audioBehindStoredVideo(sessionId);
    var next = heldVideo(sessionId, FIRST_LISTED_VARIANT, 102);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 102);
    assertThat(answer(next)).isInstanceOf(SegmentDelivery.Ready.class);
    var started = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    transcodeExecutor.awaitStartedRequestCount(started + 1);
    uploadRendition(sessionId, OTHER_TRACK, "segment101.m4s");

    assertThat(StoredSegments.bytes(answer(audio))).isEqualTo("track 2 segment101.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@101", "480p@100", "480p@101");
  }

  @Test
  @DisplayName(
      "Should replace a dead job attempt once, from an older held audio rendition's missing"
          + " segment, when that request and a held video request race to recover it")
  void shouldReplaceADeadAttemptOnceFromAnOlderHeldAudioSegmentWhenAudioAndVideoRaceToRecoverIt()
      throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var sessionId = startedRenditionsSession();
      var audio = audioBehindStoredVideo(sessionId);
      var next = heldVideo(sessionId, FIRST_LISTED_VARIANT, 102);
      var started = transcodeExecutor.getStartedRequests().size();

      transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
      transcodeExecutor.awaitStartedRequestCount(started + 1);
      uploadVideo(sessionId, FIRST_LISTED_VARIANT, 102);
      uploadRendition(sessionId, OTHER_TRACK, "segment101.m4s");

      assertThat(answer(next)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(answer(audio)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts(sessionId)).containsExactly("480p@0", "480p@101", "480p@100", "480p@101");
    }
  }

  @ParameterizedTest(name = "{0} request recovers first")
  @EnumSource
  @DisplayName(
      "Should replace a dead job attempt once, from an older held audio rendition's missing"
          + " segment, when either that audio request or a held video request recovers it first")
  void shouldReplaceADeadAttemptOnceFromAnOlderHeldAudioSegmentWhenEitherRequestRecoversItFirst(
      FirstToRecover first) throws Exception {
    var sessionId = startedRenditionsSession();
    var audio = audioBehindStoredVideo(sessionId);
    var next = heldVideo(sessionId, FIRST_LISTED_VARIANT, 102);
    awaitQuiescent(audio, next);
    segmentStore.holdReads(Set.of(first.secondRequestsRead));
    var started = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    transcodeExecutor.awaitStartedRequestCount(started + 1);
    segmentStore.awaitHeldReaders(1);
    segmentStore.releaseReads(1);
    awaitQuiescent(audio, next);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 102);
    uploadRendition(sessionId, OTHER_TRACK, "segment101.m4s");

    assertThat(answer(next)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(answer(audio)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@101", "480p@100", "480p@101");
  }

  // Holds the read of the request that recovers second, so it looks only after the other request
  // has replaced the dead job attempt.
  enum FirstToRecover {
    VIDEO("audio/2/segment101.m4s"),
    AUDIO("480p/segment102.m4s");

    private final String secondRequestsRead;

    FirstToRecover(String secondRequestsRead) {
      this.secondRequestsRead = secondRequestsRead;
    }
  }

  // A request parked on its next wake holds it in the count until it fires, so a request counted
  // and parked has finished its look.
  @SafeVarargs
  private void awaitQuiescent(BoundedTask<SegmentDelivery>... held) {
    var parked = List.of(held);
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(Duration.ofSeconds(5))
        .until(() ->
            transcodeExecutor.heldRequestCount() == parked.size()
                && parked.stream().allMatch(BoundedTask::isAwaitingALatchWithDeadline));
  }

  @Test
  @DisplayName(
      "Should continue the variant that the player switched to on the software encoder when an"
          + " audio rendition's request finds that variant's hardware encoder failed while the"
          + " request looked")
  void shouldContinueTheSwitchedToVariantInSoftwareWhenAnAudioRequestFindsItsHardwareEncoderFailed()
      throws Exception {
    var sessionId = startedRenditionsSession();
    startedByItsInitializationSegment(sessionId, OTHER_VARIANT);
    uploadVideo(sessionId, OTHER_VARIANT, 0);
    transcodeExecutor.failHardwareEncoder(reg(sessionId), OTHER_VARIANT);
    segmentStore.holdReads(Set.of("audio/2/segment1.m4s"));
    var audio = audioAsync(sessionId, OTHER_TRACK, "segment1.m4s");
    segmentStore.awaitHeldReaders(1);

    assertThat(coordinator.deliver(reg(sessionId), OTHER_VARIANT, videoName(OTHER_VARIANT, 0)))
        .isInstanceOf(SegmentDelivery.Ready.class);
    segmentStore.releaseReads(1);

    assertThat(answer(audio)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(
            RequestedVariantHardwareEncoderFailedEvent.builder()
                .registration(reg(sessionId))
                .variantLabel(OTHER_VARIANT)
                .build());
  }

  // 480p stored video segment 1 but none of its audio before its job attempt ended. The refused
  // switch leaves the player on stored 480p video, so only an audio request can resume 480p.
  @Test
  @DisplayName(
      "Should resume the played variant at the segment and deliver an audio rendition's missing"
          + " segment when a refused switch fell back to stored video and a job slot frees")
  void shouldResumeThePlayedVariantForAMissingAudioSegmentWhenARefusedSwitchFellBackToStoredVideo()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    storeBothRenditions(sessionId, 0, 0);
    assertThat(
            coordinator.deliver(
                reg(sessionId), FIRST_LISTED_VARIANT, videoName(FIRST_LISTED_VARIANT, 0)))
        .isInstanceOf(SegmentDelivery.Ready.class);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 1);
    transcodeExecutor.markDead(sessionId, FIRST_LISTED_VARIANT);
    transcodeExecutor.limitJobSlots(1);
    var otherId = startedRenditionsSession();

    assertThat(answer(videoAsync(sessionId, OTHER_VARIANT, 1)))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(
            coordinator.deliver(
                reg(sessionId), FIRST_LISTED_VARIANT, videoName(FIRST_LISTED_VARIANT, 1)))
        .isInstanceOf(SegmentDelivery.Ready.class);
    transcodeExecutor.stop(reg(otherId));
    var startsBefore = starts(sessionId).size();
    var audio = relocatingAudio(sessionId, DEFAULT_TRACK, "segment1.m4s");
    uploadRendition(sessionId, DEFAULT_TRACK, "segment1.m4s");

    assertThat(StoredSegments.bytes(answer(audio)))
        .isEqualTo(renditionBytes(DEFAULT_TRACK, "segment1.m4s"));
    var startsAfter = starts(sessionId);
    assertThat(startsAfter.subList(startsBefore, startsAfter.size())).containsExactly("480p@1");
  }

  // An initialization segment's request starts its variant on demand; the player still requests
  // the variant whose media segments it fetched last.
  private void startedByItsInitializationSegment(UUID sessionId, String variantLabel) {
    var initialization = SegmentNames.storedSegmentName(variantLabel, "init.mp4");
    segmentStore.addSegment(reg(sessionId), initialization, new byte[] {1});

    assertThat(coordinator.deliver(reg(sessionId), variantLabel, initialization))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).contains(variantLabel + "@0");
  }

  private BoundedTask<SegmentDelivery> audioBehindStoredVideo(UUID sessionId) throws Exception {
    var audio = relocatingAudio(sessionId, OTHER_TRACK, "segment101.m4s");
    var seek = startingVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 100);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);
    storeBothRenditions(sessionId, 100, 100);
    storeRendition(sessionId, DEFAULT_TRACK, "segment101.m4s");
    uploadVideo(sessionId, FIRST_LISTED_VARIANT, 101);
    assertThat(audio.isDone()).isFalse();
    return audio;
  }

  @Test
  @DisplayName(
      "Should name the registration as missing when an audio rendition's segment is requested"
          + " without one")
  void shouldNameTheRegistrationAsMissingWhenAnAudioRenditionsSegmentIsRequestedWithoutOne() {
    assertThatThrownBy(() -> coordinator.deliverAudioRendition(null, OTHER_TRACK, "init.mp4"))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("registration");
  }

  @Test
  @DisplayName(
      "Should name the segment name as missing when an audio rendition's segment is requested"
          + " without one")
  void shouldNameTheSegmentNameAsMissingWhenAnAudioRenditionsSegmentIsRequestedWithoutOne() {
    var registration = reg(startedRenditionsSession());

    assertThatThrownBy(() -> coordinator.deliverAudioRendition(registration, OTHER_TRACK, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("segmentName");
  }
}
