package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ProbeFixture.keyframesAtMillis;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.extinfDurations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Stream Session Lower Variant Tests")
class StreamSessionLowerVariantTest {

  private static final Pattern CODECS_ATTRIBUTE = Pattern.compile("CODECS=\"([^\"]+)\"");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final SegmentDeliveryCoordinator coordinator = rig.coordinator();
  private final ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private final ServerUploadBudget uploadBudget = rig.uploadBudget();

  @Test
  @DisplayName("Should offer only the copy when Original copies the video")
  void shouldOfferOnlyTheCopyWhenOriginalCopiesTheVideo() {
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
    assertThat(session.getHandle()).isPresent();
  }

  @Test
  @DisplayName("Should list the encoded variants below the copy when Auto copies the video")
  void shouldListTheEncodedVariantsBelowTheCopyWhenAutoCopiesTheVideo() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactly(
            tuple("720p", 1280, 720), tuple("480p", 854, 480), tuple("360p", 640, 360));
  }

  @Test
  @DisplayName("Should start only the copy when an Auto stream session lists lower variants")
  void shouldStartOnlyTheCopyWhenAnAutoStreamSessionListsLowerVariants() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(copy -> {
          assertThat(copy.variantLabel()).isEqualTo(StreamSession.defaultVariant());
          assertThat(copy.transcodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
        });
  }

  @Test
  @DisplayName("Should leave out a lower variant when the copy's bitrate does not exceed it")
  void shouldLeaveOutALowerVariantWhenTheCopysBitrateDoesNotExceedIt() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(2_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "360p");
  }

  @Test
  @DisplayName("Should list every lower variant when the probe does not know the copy's bitrate")
  void shouldListEveryLowerVariantWhenTheProbeDoesNotKnowTheCopysBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // The 1080p tier's bitrate is far below this copy's, but a second 1080p picture gives the player
  // nothing smaller to switch to (ADR 0050).
  @Test
  @DisplayName(
      "Should leave out an encoded variant of the copy's own picture size when the copy's bitrate"
          + " exceeds that variant's")
  void shouldLeaveOutAVariantOfTheCopysOwnPictureSizeWhenTheCopysBitrateExceedsIt() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(20_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // The stream URLs sign the decision, so it names no encode that the stream session never runs.
  @Test
  @DisplayName(
      "Should plan no lower variant encode beside a copy when no quality tier is smaller than the"
          + " source")
  void shouldPlanNoLowerVariantEncodeBesideACopyWhenNoQualityTierIsSmallerThanTheSource() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(640).height(360).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
    assertThat(session.getTranscodeDecision().lowerVariantEncode()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list the copy first and each lower variant below it when Auto copies the video")
  void shouldListTheCopyFirstAndEachLowerVariantBelowItWhenAutoCopiesTheVideo() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(listedVariants(session))
        .containsExactly("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF")))
        .extracting(StreamSessionLowerVariantTest::codecsAttribute)
        .containsExactly(
            "avc1.640028,mp4a.40.2",
            "avc1.64001F,mp4a.40.2",
            "avc1.64001E,mp4a.40.2",
            "avc1.64001E,mp4a.40.2");
  }

  @Test
  @DisplayName(
      "Should start the lower variant's encode when the player first requests one of its"
          + " segments")
  void shouldStartTheLowerVariantsEncodeWhenThePlayerFirstRequestsOneOfItsSegments() {
    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.variantLabel()).isEqualTo("480p");
    assertThat(lower.transcodeDecision().transcodeMode()).isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(lower.transcodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.H264_HIGH);
    assertThat(lower.width()).isEqualTo(854);
    assertThat(lower.startSequenceNumber()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should run a lower variant on the copy's segments when it starts after segment zero")
  void shouldRunALowerVariantOnTheCopysSegmentsWhenItStartsAfterSegmentZero() {
    // A keyframe every 2 s up to 118 s leaves the last 6 s slot, 120 s to 121 s, without one, so
    // the copy lists 20 segments where the grid has 21.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(121))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), Duration.ofSeconds(119)))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.mediaSegmentCount()).isEqualTo(20);
    // The encode reads from the last keyframe at least half a second before 12 s, not from the
    // copy's keyframe at 12 s.
    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofSeconds(10));
  }

  @Test
  @DisplayName("Should read a lower variant from the source's start when it starts at segment zero")
  void shouldReadALowerVariantFromTheSourcesStartWhenItStartsAtSegmentZero() {
    var lower = firstLowerVariantJobFor("480p", "480p/segment0.m4s");

    assertThat(lower.keyframeSeekPosition()).isEmpty();
    assertThat(lower.readFromLastKeyframePresentingAtOrBefore()).isEmpty();
  }

  // At the 6 s period, keyframes 10 s apart open the copy's segments at 0, 10, 20, 30 and 40 s, so
  // segment 3 starts at 30 s, in slot 5. The encode reads from the last keyframe at least half a
  // second before that start, at 20 s, not from one before slot 3's grid start at 18 s.
  @Test
  @DisplayName(
      "Should seek a lower variant's encode from the last keyframe at least half a second before"
          + " the copy's start of its first segment when the copy merges slots")
  void shouldSeekALowerVariantsEncodeFromTheKeyframeBeforeTheCopysStartWhenTheCopyMergesSlots() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(50))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(40)))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment3.m4s");

    assertThat(lower.startSequenceNumber()).isEqualTo(3);
    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofSeconds(20));
  }

  // The keyframes at 5.8 s and 7 s lie on both sides of slot 1's start at 6 s. The copy's segment 1
  // opens at 7 s, so the encode reads from 5.8 s, half a second or more before it.
  @Test
  @DisplayName(
      "Should seek a lower variant from the keyframe before the copy's start when that start lies"
          + " inside its slot")
  void shouldSeekALowerVariantFromTheKeyframeBeforeTheCopysStartWhenThatStartLiesInsideItsSlot() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(keyframesAtMillis(0, 5_800, 7_000, 13_000, 19_000))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment1.m4s");

    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofMillis(5_800));
    assertThat(lower.readFromLastKeyframePresentingAtOrBefore()).contains(Duration.ofMillis(6_500));
  }

  // The copy's segments open at its keyframes, and the lower variant forces its keyframes at the
  // same exact starts, so a player that switches between them at a segment boundary repeats or
  // skips less than one output frame (ADR 0050).
  @Test
  @DisplayName(
      "Should carry the copy's exact segment starts when the player requests a lower variant")
  void shouldCarryTheCopysExactSegmentStartsWhenThePlayerRequestsALowerVariant() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(50))
            .keyframes(keyframesAtMillis(0, 6_500, 12_500, 23_000, 31_000, 40_000))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.exactSegmentStarts())
        .hasValue(
            new ExactSegmentStarts(
                List.of(0L, 6_500L, 12_500L, 23_000L, 31_000L, 40_000L), new Fraction(1, 1_000)))
        .isEqualTo(transcodeExecutor.getStartedRequests().getFirst().exactSegmentStarts());
  }

  // RFC 8216 §6.2.4: a player can switch between variants whose content has matching timestamps and
  // one target duration. The copy merges the slots [12 s, 18 s) and [24 s, 30 s), so each lower
  // variant lists its four segments, not the plain grid's six.
  @Test
  @DisplayName(
      "Should list the copy's merged segments in each lower variant's media playlist when the"
          + " copy merges slots without a keyframe")
  void shouldListTheCopysMergedSegmentsInEachLowerVariantsPlaylistWhenTheCopyMergesSlots() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(36)))
            .build());
    var playlists = new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p")
        .allSatisfy(label -> {
          var playlist = playlists.generateMediaPlaylist(session, label, "token");
          assertThat(extinfDurations(playlist))
              .containsExactly("10.000000", "10.000000", "10.000000", "6.000000");
          assertThat(playlist).contains("#EXT-X-TARGETDURATION:10\n");
        });
  }

  // Creates an Auto copy session, then requests a lower variant's segment as its player would, and
  // answers the job that the request started.
  private TranscodeRequest firstLowerVariantJobFor(String variantLabel, String segmentName) {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    var delivery =
        CompletableFuture.supplyAsync(
            () -> coordinator.deliver(registration, variantLabel, segmentName));
    transcodeExecutor.awaitStartedRequestCount(2);
    upload(session, variantLabel, segmentName);

    assertThat(delivery.join()).isInstanceOf(SegmentDelivery.Ready.class);
    return transcodeExecutor.getStartedRequests().getLast();
  }

  private static String codecsAttribute(String streamInf) {
    var matcher = CODECS_ATTRIBUTE.matcher(streamInf);
    assertThat(matcher.find()).as("CODECS in %s", streamInf).isTrue();
    return matcher.group(1);
  }

  // The copy stores its segments at the stream session's root, not under its label. Its segment 0
  // shows that its attempt reaches segment 4 without a relocation, so it keeps running even when
  // no worker has room for the lower variant.
  @Test
  @DisplayName(
      "Should keep the copy running when the player requests a lower variant's segment that the"
          + " copy reaches without a relocation")
  void shouldKeepTheCopyRunningWhenThePlayerRequestsALowerVariantsSegmentTheCopyReaches() {
    transcodeExecutor.limitJobSlots(1);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    publishFirstSegmentFromTheRunningAttempt(session);
    producerLifecycle.completeVariantSwitch(
        producerLifecycle.prepareRequestedVariant(
            registration, StreamSession.defaultVariant(), "segment0.m4s"));
    createEncodeSession();

    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment4.m4s");

    assertThat(transcodeExecutor.isRunning(registration, "720p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, StreamSession.defaultVariant())).isTrue();
  }

  // ADR 0089: the variant that the player leaves runs until the switch delivers, also beside a
  // copy.
  @ParameterizedTest(name = "from {0} to {1}")
  @CsvSource({"default, 720p", "720p, default"})
  @DisplayName(
      "Should stop the variant that the player left when it receives the first segment after a"
          + " switch between a copy and its lower variant")
  void shouldStopTheLeftVariantWhenASwitchBetweenACopyAndItsLowerVariantDelivers(
      String left, String next) {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    producerLifecycle.completeVariantSwitch(
        producerLifecycle.prepareRequestedVariant(registration, left, segmentOf(left, 0)));
    var switching =
        producerLifecycle.prepareRequestedVariant(registration, next, segmentOf(next, 1));
    var runningDuringTheSwitch =
        Stream.of(left, next)
            .filter(label -> transcodeExecutor.isRunning(registration, label))
            .toList();

    producerLifecycle.completeVariantSwitch(switching);

    assertThat(runningDuringTheSwitch).containsExactly(left, next);
    assertThat(transcodeExecutor.isRunning(registration, left)).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, next)).isTrue();
  }

  private static String segmentOf(String variantLabel, int sequenceNumber) {
    var name = "segment" + sequenceNumber + ".m4s";
    return variantLabel.equals(StreamSession.defaultVariant()) ? name : variantLabel + "/" + name;
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createEncodeSession() {
    return rig.createEncodeSession();
  }

  private void upload(StreamSession session, String variantLabel, String segmentName) {
    rig.upload(session, variantLabel, segmentName);
  }

  private void publishFirstSegmentFromTheRunningAttempt(StreamSession session) {
    rig.publishFirstSegmentFromTheRunningAttempt(session);
  }

  private List<String> listedVariants(StreamSession session) {
    return StreamSessionServiceRig.listedVariants(session, uploadBudget);
  }
}
