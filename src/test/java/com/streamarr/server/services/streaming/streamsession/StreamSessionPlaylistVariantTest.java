package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Playlist Variant Tests")
class StreamSessionPlaylistVariantTest {

  private static final ExecutionTargetId H264_WORKER = new ExecutionTargetId("h264-worker");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeSegmentStore segmentStore = rig.segmentStore();
  private final ServerSettingsService serverSettings = rig.serverSettings();
  private final StreamSessionService service = rig.service();
  private final SegmentDeliveryCoordinator coordinator = rig.coordinator();
  private final ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private final ServerUploadBudget uploadBudget = rig.uploadBudget();

  @Test
  @DisplayName(
      "Should start only the 480p variant when an Auto stream session uses the default ladder")
  void shouldStartOnlyThe480pVariantWhenAnAutoStreamSessionUsesTheDefaultLadder() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.variantLabel()).isEqualTo("480p");
          assertThat(request.startSequenceNumber()).isZero();
        });
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
  }

  @Test
  @DisplayName(
      "Should list the variant nearest 2000 kb/s first and the others from highest to lowest when"
          + " an Auto stream session encodes")
  void
      shouldListTheVariantNearest2000KbpsFirstAndTheOthersFromHighestToLowestWhenAnAutoStreamSessionEncodes() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .width(1280)
            .height(720)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(playlist.lines().filter(line -> line.contains("/stream.m3u8?")))
        .containsExactly(
            "480p/stream.m3u8?" + streamUrlQuery(session, "t"),
            "720p/stream.m3u8?" + streamUrlQuery(session, "t"),
            "360p/stream.m3u8?" + streamUrlQuery(session, "t"));
  }

  // The player plays the variant that the stream session started for its playlist until it
  // receives a segment, so a failure that it reports before then is that variant's.
  @Test
  @DisplayName(
      "Should answer the variant started for the playlist as the played one when the upload budget"
          + " leaves out the copy and the player has received no segment")
  void shouldAnswerTheVariantStartedForThePlaylistAsPlayedWhenTheBudgetLeavesOutTheCopy() {
    var session = createCopyThatTheUploadBudgetLeavesOut();

    assertThat(service.playedVariantOf(session.getRegistration())).contains("720p");
  }

  // The player's first media request arrives before its segment does, and a failure that it reports
  // in between is that variant's.
  @Test
  @DisplayName(
      "Should answer the requested variant as the played one when the player has requested a media"
          + " segment and received none")
  void shouldAnswerTheRequestedVariantAsPlayedWhenThePlayerHasRequestedASegmentAndReceivedNone() {
    var session = createCopyThatTheUploadBudgetLeavesOut();

    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "480p", "480p/segment0.m4s");

    assertThat(service.playedVariantOf(session.getRegistration())).contains("480p");
  }

  // The player shows what it buffered while it waits for the variant that it switches to.
  @Test
  @DisplayName(
      "Should answer the last delivered variant as the played one when the player requests another"
          + " variant and has received no segment of it")
  void shouldAnswerTheLastDeliveredVariantAsPlayedWhenThePlayerRequestsAnother() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = createCopyThatTheUploadBudgetLeavesOut();
    assertThat(coordinator.deliver(session.getRegistration(), "720p", "720p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "480p", "480p/segment1.m4s");

    assertThat(service.playedVariantOf(session.getRegistration())).contains("720p");
  }

  @Test
  @DisplayName(
      "Should answer no played variant when the copy started and the player has requested no media"
          + " segment, or when the stream session ended")
  void shouldAnswerNoPlayedVariantWhenThePlayerRequestedNoneOrTheStreamSessionEnded() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var beforeAnyRequest = service.playedVariantOf(session.getRegistration());
    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "720p", "720p/segment0.m4s");

    service.endStreamSession(session.getRegistration());

    assertThat(beforeAnyRequest).isEmpty();
    assertThat(service.playedVariantOf(session.getRegistration())).isEmpty();
  }

  // Streams get 80% of 11 Mb/s. Another copy counts at its 5 Mb/s average, so this one does not
  // fit, and its 720p variant does.
  private StreamSession createCopyThatTheUploadBudgetLeavesOut() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  @Test
  @DisplayName(
      "Should start the top variant that the upload budget keeps when it creates a stream session"
          + " whose first-listed variant the budget leaves out")
  void shouldStartTheTopKeptVariantWhenItCreatesAStreamSessionWhoseFirstListedVariantIsLeftOut() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy's 5 Mb/s average, so the encode's
    // playlist leaves out its first-listed 480p and keeps only 360p.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("360p");
  }

  @Test
  @DisplayName("Should start the first-listed variant up front when it fits the upload budget")
  void shouldStartTheFirstListedVariantUpFrontWhenItFitsTheUploadBudget() {
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(started -> {
          assertThat(started.registration()).isEqualTo(session.getRegistration());
          assertThat(started.variantLabel()).isEqualTo("480p");
        });
  }

  @Test
  @DisplayName(
      "Should deliver the first variant of the playlist when the worker job slots fill between"
          + " creating the stream session and serving its first playlist")
  void shouldDeliverThePlaylistsFirstVariantWhenTheJobSlotsFillBeforeTheFirstPlaylist() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The budget leaves out the encode's first-listed 480p. Encodes over the local network then ask
    // for each of the workers' 3 job slots before the player reads its playlist.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    for (var encode = 0; encode < 3; encode++) {
      service.createSession(localNetworkEncode());
    }

    assertThat(transcodeExecutor.availableSlots()).isZero();

    var firstVariant = listedVariants(session).getFirst().split("/")[0];
    assertThat(
            coordinator.deliver(
                session.getRegistration(), firstVariant, firstVariant + "/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should start the first-listed variant in the place of the variant that creation started"
          + " when the first playlist no longer leaves the first-listed variant out")
  void shouldStartTheFirstListedVariantInThePlaceOfTheCreationStartedVariantWhenTheBudgetFrees() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // Creation starts 360p instead of 480p, and two other encodes take the rest of the workers' 3
    // job slots. The copy ends before the player reads its playlist, so 480p fits again.
    transcodeExecutor.limitJobSlots(3);
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    for (var encode = 0; encode < 2; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    service.endStreamSession(copy.getRegistration());

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver the top kept variant's first segment when another stream session asks for the"
          + " last job slot after the playlist that leaves the first-listed variant out")
  void shouldDeliverTheTopKeptVariantWhenAnotherSessionAsksForTheLastSlotAfterThePlaylist() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The playlist starts at 360p. Two encodes leave one of the workers' 3 job slots free, and a
    // third encode asks for it after the playlist is served.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    for (var encode = 0; encode < 2; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    service.createSession(localNetworkEncode());

    assertThat(coordinator.deliver(registration, "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver the top kept variant when another stream session asks for the last job slot"
          + " after a playlist served again leaves out the variant that the player plays")
  void shouldDeliverTheTopKeptVariantWhenAPlaylistServedAgainLeavesOutThePlayedVariant() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The player plays 480p before the budget is on. The playlist served again starts 360p in the
    // last of the workers' 3 job slots, before another encode asks for it.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    service.createSession(localNetworkEncode());

    assertThat(coordinator.deliver(registration, "360p", "360p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist served again started when a request for the played"
          + " variant arrives after it")
  void shouldKeepThePlaylistsStartedVariantWhenARequestForThePlayedVariantArrivesAfterIt() {
    // 360p takes the last of the workers' 3 job slots while the player plays 480p. A request for
    // 480p's next segment, sent before the player read the new playlist, must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should free the job slot of the variant that a playlist started when a later playlist lists"
          + " the played variant again and the player goes on with it")
  void shouldFreeThePlaylistsVariantsSlotWhenALaterPlaylistListsThePlayedVariantAgain() {
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    deliverTheNext480pSegment(session);

    accepted(service.createSession(localNetworkEncode()));
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist started when the playlists after it list the played"
          + " variant again and then leave it out again")
  void shouldKeepThePlaylistsVariantWhenTheLastPlaylistLeavesThePlayedVariantOutAgain() {
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    deliverTheNext480pSegment(session);

    assertThat(service.createSession(localNetworkEncode()))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start the variant whose initialization segment the player requests in the place of"
          + " the variant that an earlier playlist started when no job slot is free")
  void shouldStartTheRequestedInitVariantInTheEarlierPlaylistsVariantsPlaceWhenNoSlotIsFree() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(coordinator.deliver(session.getRegistration(), "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver the playlist's variant when another encode takes the job slot that it gave up"
          + " for a requested initialization segment")
  void shouldDeliverThePlaylistsVariantWhenAnotherEncodeTakesTheJobSlotThatItGaveUp() {
    // Another server instance's encode takes 360p's slot before 720p starts, so the workers have 2
    // slots left for this instance's encodes. 720p does not start.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.afterNextVariantStop(() -> transcodeExecutor.limitJobSlots(2));
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);

    var delivery = coordinator.deliver(registration, "360p", "360p/segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the playlist's variant when the player requests another variant's initialization"
          + " segment and the playlist's variant runs on a worker that takes no more job attempts")
  void shouldKeepThePlaylistsVariantWhenAnInitRequestCouldNotUseItsWorkersJobSlot() {
    // 360p's worker ends its job attempts without taking more, and a full one joins. The slot that
    // 360p would give up starts no 720p.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.setExecutionTargets(List.of(H264_WORKER));

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the playlist's variant when the player requests an audio rendition's"
          + " initialization segment after the played variant ended and no job slot is free")
  void shouldKeepThePlaylistsVariantWhenAnAudioInitRequestComesAfterThePlayedVariantEnded() {
    // The played 480p would write the audio. Its job attempt ended, and another encode took its job
    // slot. Any job attempt that starts now stores the initialization segment.
    transcodeExecutor.setDeliversAudioRenditions(true);
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).contains(1);
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    accepted(service.createSession(localNetworkEncode()));
    storeAsEachVariantStarts(registration, "audio/1/init.mp4");

    var delivery = coordinator.deliverAudioRendition(registration, 1, "init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should replace the playlist's variant at the requested segment when an earlier request had"
          + " started that variant at another segment before the playlist started it again")
  void shouldReplaceThePlaylistsVariantAtTheRequestedSegmentWhenAnEarlierRequestHadStartedIt() {
    // The player asked for 360p's segment 1 and went back to 480p, which stopped 360p. The playlist
    // starts 360p again after segment 10, where the player is, and that job attempt ends.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    segmentStore.addSegment(registration, "480p/segment10.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment10.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    storeAsEachVariantStarts(registration, "360p/segment11.m4s");

    assertThat(coordinator.deliver(registration, "360p", "360p/segment11.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(request -> request.variantLabel().equals("360p"))
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(1, 11, 11);
  }

  @Test
  @DisplayName(
      "Should keep the played variant when the player requests another variant's initialization"
          + " segment after the playlist's variant ended and no job slot is free")
  void shouldKeepThePlayedVariantWhenAnInitRequestComesAfterThePlaylistsVariantEnded() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    accepted(service.createSession(localNetworkEncode()));

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the played variant when the player asks again for the initialization segment of"
          + " a variant whose job attempt ended, as the playlist's variant did, and no job slot is"
          + " free")
  void shouldKeepThePlayedVariantWhenAnInitIsRetriedAfterThePlaylistsVariantEnded() {
    // 480p plays in one of the workers' 2 job slots. 720p ends without its initialization segment,
    // then 360p, which the playlist started. Another encode takes the free slot.
    transcodeExecutor.limitJobSlots(2);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    accepted(service.createSession(localNetworkEncode()));
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player plays when a playlist lists it during a switch and"
          + " the player requests a third variant's initialization segment")
  void shouldKeepThePlayedVariantWhenAPlaylistListsItDuringASwitchAndAThirdInitIsRequested() {
    // The player plays 360p, which creation started, and switches to 480p from a playlist that it
    // read before the budget was on. Another encode takes the last of the workers' 3 job slots.
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    assertThat(coordinator.deliver(registration, "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/segment1.m4s");
    accepted(service.createSession(localNetworkEncode()));
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  // The player plays 480p, and other encodes take the rest of the workers' 3 job slots.
  private StreamSession playWhileAPlaylistStarts360pInTheLastJobSlot() {
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    accepted(service.createSession(localNetworkEncode()));
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(transcodeExecutor.availableSlots()).isZero();
    return session;
  }

  private void deliverTheNext480pSegment(StreamSession session) {
    segmentStore.addSegment(session.getRegistration(), "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep a running variant that a playlist served again lists first when a request for"
          + " the played variant arrives after it")
  void shouldKeepTheRunningTopKeptVariantWhenARequestForThePlayedVariantArrivesAfterThePlaylist() {
    // An initialization request starts 360p in the last of the workers' 3 job slots, so the
    // playlist served again starts nothing. A request for 480p's next segment, sent before the
    // player read that playlist, must not free 360p's slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist served again started when the player's first segment,"
          + " requested before that playlist, is delivered after it")
  void shouldKeepThePlaylistsStartedVariantWhenTheFirstSegmentRequestedBeforeItIsDelivered() {
    // While the player's request for 480p's first segment waits, a playlist served again starts
    // 360p in the last of the workers' 3 job slots. The delivery must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    var registration = session.getRegistration();
    var firstRequest =
        producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s");
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    producerLifecycle.completeVariantSwitch(firstRequest);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should replace a variant's dead job attempt in the place of the variant that a playlist"
          + " served again started when the player asks for its initialization segment again")
  void shouldReplaceADeadJobAttemptInThePlaceOfThePlaylistsVariantWhenThePlayerRetriesInit() {
    // The played 480p takes one of the workers' 2 job slots. 720p, from the playlist read before
    // the budget was on, ends without its initialization segment. The playlist served again starts
    // 360p in the free slot, so 720p's replacement can run only in 360p's place.
    transcodeExecutor.limitJobSlots(2);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(transcodeExecutor.availableSlots()).isZero();
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should ask the full worker for room to replace the dead job attempt of the running variant"
          + " that a served playlist keeps when a new viewer asks for its initialization segment"
          + " again")
  void shouldAskForRoomToReplaceTheKeptVariantWhenANewViewerRetriesItsInit() {
    // Creation starts 480p, the player's initialization request starts 360p, and the playlist keeps
    // 360p. Both job attempts end, and the worker then runs its maximum number of encodes.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "360p", "360p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .last()
        .extracting(TranscodeRequest::preemptionPolicy)
        .isEqualTo(PreemptionPolicy.LEFT_VARIANT);
  }

  @Test
  @DisplayName(
      "Should ask the full worker for room to replace the dead job attempt of the first-listed"
          + " variant that took the place of the variant that creation started when a new viewer"
          + " asks for its initialization segment again")
  void shouldAskForRoomToReplaceTheVariantThatTookCreationsPlaceWhenANewViewerRetriesItsInit() {
    // Creation starts 360p, but the first playlist lists 480p first again, and the worker has only
    // 1 job slot. So 480p starts in 360p's place. 480p's job attempt ends, and the worker then runs
    // its maximum number of encodes.
    transcodeExecutor.limitJobSlots(1);
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    service.endStreamSession(copy.getRegistration());
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/init.mp4");
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "480p", "480p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .last()
        .extracting(TranscodeRequest::preemptionPolicy)
        .isEqualTo(PreemptionPolicy.LEFT_VARIANT);
  }

  @Test
  @DisplayName(
      "Should ask the full worker for room to replace the dead job attempt of the lower variant that"
          + " creation started in place of the copy when a new viewer asks for its initialization"
          + " segment")
  void shouldAskForRoomForTheLowerVariantThatCreationStartedWhenItsInitIsRequested() {
    // The budget leaves out the copy, so creation starts 720p. Its job attempt ends, and the worker
    // then runs its maximum number of encodes.
    var registration = createCopyThatTheUploadBudgetLeavesOut().getRegistration();
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .last()
        .extracting(TranscodeRequest::preemptionPolicy)
        .isEqualTo(PreemptionPolicy.LEFT_VARIANT);
  }

  @Test
  @DisplayName(
      "Should keep the lower variant that creation started when the player requests the copy's"
          + " initialization segment and the worker holds no more copies")
  void shouldKeepTheLowerVariantThatCreationStartedWhenTheRequestedCopyFindsNoPlace() {
    // The budget leaves out the copy, so creation starts 720p. An encode takes no copy's place, so
    // stopping 720p would make no room.
    var registration = createCopyThatTheUploadBudgetLeavesOut().getRegistration();
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 0);

    var delivery = coordinator.deliver(registration, StreamSession.defaultVariant(), "init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start the variant whose initialization segment the player requests in the place of"
          + " the variant that a playlist served again started when no job slot is free")
  void shouldStartTheRequestedInitVariantInThePlaylistsVariantsPlaceWhenNoJobSlotIsFree() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // 360p takes the last of the workers' 3 job slots after the player played 480p. From the
    // playlist it read before the budget was on, the player picks 720p instead.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the variant that took the place of a playlist's variant when a request for the"
          + " played variant arrives after it")
  void shouldKeepTheVariantThatTookThePlaylistsPlaceWhenARequestForThePlayedVariantArrivesAfter() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // 720p takes the job slot of the 360p that a playlist served again started. A request for
    // 480p's next segment, sent before the player read that playlist, must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start a third variant whose initialization segment the player requests in the place"
          + " of the variant that took the place of a playlist's variant when no job slot is free")
  void shouldStartAThirdVariantInThePlaceOfTheOneThatTookThePlaylistsPlaceWhenNoSlotIsFree() {
    var registration = playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot();

    var delivery = coordinator.deliver(registration, "1080p", "1080p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that took the place of a playlist's variant when the player asks for"
          + " a third variant's initialization segment after it requested a media segment of the"
          + " variant that took the place")
  void shouldKeepTheVariantThatTookThePlaylistsPlaceWhenThePlayerRequestedItsMediaSegment() {
    var registration = playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment1.m4s");

    var delivery = coordinator.deliver(registration, "1080p", "1080p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop the variant that a playlist served again started when the player switches to it"
          + " and then to a third variant")
  void shouldStopThePlaylistsStartedVariantWhenThePlayerSwitchesToItAndThenToAThirdVariant() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "360p", "360p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var delivery = coordinator.deliver(registration, "720p", "720p/segment2.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
  }

  // The player plays 480p, and another encode takes one of the workers' 3 job slots. The playlist
  // starts 360p in the last one, and the player's initialization request then starts 720p there.
  private StreamSessionRegistration playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.availableSlots()).isZero();
    return registration;
  }

  @Test
  @DisplayName(
      "Should keep the variant that the upload budget started for another stream session when a"
          + " player requests an initialization segment and no job slot is free")
  void shouldKeepAnotherSessionsStartedVariantWhenAnInitializationRequestFindsNoFreeJobSlot() {
    // The budget leaves room for 360p alone, so creation starts it for one viewer. The asking
    // viewer's first-listed 480p, over the local network, takes the last of the 2 job slots.
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(2);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var other = createEncodeSession();
    var registration = createLocalNetworkSession().getRegistration();
    assertThat(transcodeExecutor.availableSlots()).isZero();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
    assertThat(transcodeExecutor.isRunning(other.getRegistration(), "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the played variant running when the player asks for another variant's"
          + " initialization segment after it switched to the running variant that a playlist"
          + " served again lists first")
  void shouldKeepThePlayedVariantWhenAnotherVariantsInitFollowsASwitchToTheRunningKeptVariant() {
    // The player requests a 360p segment, and a playlist served again leaves out 480p and keeps
    // 360p. The player receives the segment, so 480p stops and another encode takes its slot, the
    // last of 3. From the playlist it read before the budget was on, the player asks for 720p.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));
    var switchDown =
        producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    producerLifecycle.completeVariantSwitch(switchDown);
    accepted(service.createSession(localNetworkEncode()));
    storeFirstSegmentsAsEachLadderVariantStarts();

    coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  private StreamSession createLocalNetworkSession() {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
  }

  private void storeAsEachVariantStarts(
      StreamSessionRegistration registration, String segmentName) {
    transcodeExecutor.afterEachStart(request -> {
      segmentStore.addSegment(registration, segmentName, new byte[] {1});
      transcodeExecutor.heldSegmentRequests().wakeVariant(registration, request.variantLabel());
    });
  }

  private void turnTheUploadBudgetOff() {
    accepted(
        serverSettings.changeUploadBudget(
            AuthenticatedIdentityFixture.accountScopedBuilder().build(), Optional.empty()));
  }

  @Test
  @DisplayName(
      "Should offer every variant of the ladder when fewer job slots are free than the ladder has"
          + " variants")
  void shouldOfferEveryVariantOfTheLadderWhenFewerJobSlotsAreFreeThanTheLadderHasVariants() {
    transcodeExecutor.setAvailableSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(transcodeExecutor.getStartedVariants()).containsExactly("480p");
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private CreateStreamSessionCommand localNetworkEncode() {
    return rig.localNetworkEncode();
  }

  private StreamSession createEncodeSession() {
    return rig.createEncodeSession();
  }

  private StreamSession playFirstListedEncodeBesideAnActiveCopy() {
    return rig.playFirstListedEncodeBesideAnActiveCopy();
  }

  private void storeFirstSegmentsAsEachLadderVariantStarts() {
    rig.storeFirstSegmentsAsEachLadderVariantStarts();
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  private List<String> listedVariants(StreamSession session) {
    return StreamSessionServiceRig.listedVariants(session, uploadBudget);
  }
}
