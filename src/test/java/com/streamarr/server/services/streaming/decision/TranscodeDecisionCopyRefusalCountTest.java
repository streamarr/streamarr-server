package com.streamarr.server.services.streaming.decision;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The stream copy refusals that the metric counts: one for each decision that could have copied the
 * video and was refused for the source's keyframes or the segment cap, and none for a check that
 * decides nothing.
 */
@Tag("UnitTest")
@DisplayName("Transcode Decision Copy Refusal Count Tests")
class TranscodeDecisionCopyRefusalCountTest {

  private static final Duration TEN_MINUTES = Duration.ofMinutes(10);

  // Twice this bitrate over a 6 s segment comes to 150,000,000 bytes, above the 128 MiB segment
  // cap (ADR 0037).
  private static final long BITRATE_ABOVE_THE_SEGMENT_CAP = 100_000_000L;

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private final TranscodeDecisionService service =
      new TranscodeDecisionService(
          StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build(),
          meters);

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedCopies")
  @DisplayName("Should count the refused copy once when a preview comes before the decision")
  void shouldCountTheRefusedCopyOnceWhenAPreviewComesBeforeTheDecision(
      MediaProbe source, String reason) {
    var request = requestFor(source).build();

    var preview = service.preview(request);
    var decision = service.decide(request);

    assertThat(preview).isPresent().isEqualTo(decision);
    assertThat(countedRefusals()).isEqualTo(Map.of(reason, 1.0));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedCopies")
  @DisplayName(
      "Should count the refused copy once when the default track is ranked before the decision")
  void shouldCountTheRefusedCopyOnceWhenTheDefaultTrackIsRankedBeforeTheDecision(
      MediaProbe source, String reason) {
    var request = requestFor(withTwoAudioTracks(source)).build();

    var ranked = service.withBestDefaultTrack(request);
    service.decide(request.toBuilder().source(ranked).build());

    assertThat(countedRefusals()).isEqualTo(Map.of(reason, 1.0));
  }

  static Stream<Arguments> refusedCopies() {
    return Stream.of(
        Arguments.of(
            Named.of("a source whose keyframes are not reported", withoutKeyframes(source())),
            "keyframes_not_reported"),
        Arguments.of(
            Named.of("a source with a measured segment above the cap", measuredAboveTheCap()),
            "exceeds_segment_cap"),
        Arguments.of(
            Named.of("a source with an estimated segment above the cap", estimatedAboveTheCap()),
            "estimate_exceeds_segment_cap"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requestsThatCountNothing")
  @DisplayName("Should count no refusal when something else rules out the copy first")
  void shouldCountNoRefusalWhenSomethingElseRulesOutTheCopyFirst(
      TranscodeDecisionRequest request, List<DecisionReason> expected) {
    var decision = service.decide(request).orElseThrow();

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactlyElementsOf(expected);
    assertThat(countedRefusals()).isEmpty();
  }

  static Stream<Arguments> requestsThatCountNothing() {
    var withoutKeyframes = withoutKeyframes(source());
    return Stream.of(
        Arguments.of(
            Named.of(
                "a format attempt that must encode, with a measured segment above the cap",
                requestFor(measuredAboveTheCap())
                    .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                    .build()),
            List.of(DecisionReason.SEGMENT_EXCEEDS_CAP)),
        Arguments.of(
            Named.of(
                "a format attempt that must encode, with an estimated segment above the cap",
                requestFor(estimatedAboveTheCap())
                    .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                    .build()),
            List.of(DecisionReason.SEGMENT_EXCEEDS_CAP)),
        Arguments.of(
            Named.of(
                "a picture above the viewer's limit, with keyframes that are not reported",
                requestFor(withoutKeyframes)
                    .viewerLimits(limits(VideoQuality.HIGH_720P, null))
                    .build()),
            List.of(DecisionReason.KEYFRAMES_UNKNOWN, DecisionReason.PICTURE_ABOVE_VIEWER_LIMIT)),
        Arguments.of(
            Named.of(
                "video that ends early, with keyframes that are not reported",
                requestFor(withVideoThatEndsEarly(withoutKeyframes)).build()),
            List.of(DecisionReason.VIDEO_ENDS_EARLY)),
        Arguments.of(
            Named.of(
                "a burned-in subtitle, with keyframes that are not reported",
                requestFor(withoutKeyframes)
                    .selectedSubtitle(Optional.of(pgsTrack()))
                    .videoEncoders(List.of(encoderThatBurnsInPgs()))
                    .build()),
            List.of(DecisionReason.IMAGE_SUBTITLE_BURNED_IN)),
        Arguments.of(
            Named.of(
                "a viewer who chose SDR for a PQ source, with keyframes that are not reported",
                requestFor(withoutKeyframes(pqSource()))
                    .viewerLimits(limits(VideoQuality.FULL_HD_1080P, DynamicRangeChoice.SDR))
                    .build()),
            List.of(DecisionReason.VIEWER_CHOSE_SDR)),
        Arguments.of(
            Named.of(
                "a PQ copy that no worker delivers, with an estimated segment above the cap",
                requestFor(pqSource().toBuilder().bitrate(BITRATE_ABOVE_THE_SEGMENT_CAP).build())
                    .build()),
            List.of(DecisionReason.NO_WORKER_DELIVERS_COPY)));
  }

  private Map<String, Double> countedRefusals() {
    return meters.find("streamarr.streaming.stream_copy_refusals").counters().stream()
        .collect(Collectors.toMap(counter -> counter.getId().getTag("reason"), Counter::count));
  }

  // A client that plays H.264, and HEVC in SDR or PQ, with every codec family's encoder free.
  private static TranscodeDecisionRequest.TranscodeDecisionRequestBuilder requestFor(
      MediaProbe source) {
    var hevc =
        hevcEntryBuilder().compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ)).build();
    return TranscodeDecisionRequest.builder()
        .source(source)
        .capabilityDeclaration(
            defaultDeclarationBuilder().video(List.of(h264EntryBuilder().build(), hevc)).build())
        .encodableVideoCodecFamilies(Set.of("h264", "hevc", "av1"));
  }

  private static ViewerLimits limits(VideoQuality quality, DynamicRangeChoice range) {
    return ViewerLimits.of(StreamingOptions.builder().quality(quality).dynamicRange(range).build());
  }

  // An H.264 source whose copy the server accepts.
  private static MediaProbe source() {
    var audio = ProbeFixture.audioStreamBuilder("aac").index(1).channels(OptionalInt.of(2)).build();
    var source =
        StreamSessionFixture.defaultProbeBuilder()
            .duration(TEN_MINUTES)
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), TEN_MINUTES))
            .audioChannels(OptionalInt.of(2))
            .build();
    return source.toBuilder()
        .streams(List.of(ProbeFixture.videoStreamBuilder(source).build(), audio))
        .build();
  }

  private static MediaProbe pqSource() {
    var properties =
        VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
            .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
            .build();
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
            .codecString(Optional.of("hvc1.2.4.L120.90"))
            .bitDepth(OptionalInt.of(10))
            .videoProperties(Optional.of(properties))
            .dynamicRange(VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.PQ))
            .build();
    return source().toBuilder().videoCodec("hevc").videoPlaybackFacts(Optional.of(facts)).build();
  }

  private static MediaProbe withoutKeyframes(MediaProbe source) {
    return source.toBuilder().keyframes(new KeyframeKnowledge.NotReported()).build();
  }

  private static MediaProbe measuredAboveTheCap() {
    return StreamMeasurementFixture.CopySource.builder()
        .duration(Duration.ofSeconds(12))
        .keyframeMillis(List.of(0L, 6_000L))
        .videoBytes(List.of(150_000_000L, 1_000L))
        .audioCodec("aac")
        .audioBytes(List.of(1_000L, 1_000L))
        .audioPackets(List.of(100L, 100L))
        .build()
        .probe();
  }

  private static MediaProbe estimatedAboveTheCap() {
    return source().toBuilder().bitrate(BITRATE_ABOVE_THE_SEGMENT_CAP).build();
  }

  private static MediaProbe withVideoThatEndsEarly(MediaProbe source) {
    var video = source.streams().getFirst().toBuilder();
    var audio = source.streams().getLast().toBuilder();
    return source.toBuilder()
        .streams(
            List.of(
                video.endTime(Optional.of(TEN_MINUTES.minusSeconds(30))).build(),
                audio.endTime(Optional.of(TEN_MINUTES)).build()))
        .build();
  }

  private static MediaProbe withTwoAudioTracks(MediaProbe source) {
    var second = source.streams().getLast().toBuilder().index(2).build();
    return source.toBuilder()
        .streams(Stream.concat(source.streams().stream(), Stream.of(second)).toList())
        .build();
  }

  private static StreamInfo pgsTrack() {
    return StreamInfo.builder()
        .index(3)
        .codecType("subtitle")
        .codec(Optional.of("hdmv_pgs_subtitle"))
        .build();
  }

  private static WorkerVerifiedEncoder encoderThatBurnsInPgs() {
    return WorkerVerifiedEncoder.builder()
        .backend(
            EncoderBackend.builder()
                .codecFamily("h264")
                .encoder("libx264")
                .kind(EncoderBackend.Kind.SOFTWARE)
                .build())
        .keyframeVerified(true)
        .encodeFeatures(Set.of(VideoEncodeFeature.BURN_IN_PGS))
        .build();
  }
}
