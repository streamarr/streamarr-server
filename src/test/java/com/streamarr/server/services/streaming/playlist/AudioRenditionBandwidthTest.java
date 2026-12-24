package com.streamarr.server.services.streaming.playlist;

import static com.streamarr.server.fixtures.StreamMeasurementFixture.concat;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.everySecond;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.repeat;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionRequest;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylistFixture;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Bandwidth Tests")
class AudioRenditionBandwidthTest {

  private static final Pattern BANDWIDTHS =
      Pattern.compile("BANDWIDTH=(\\d+),AVERAGE-BANDWIDTH=(\\d+),");
  private static final AudioDecision STEREO_16_BIT_FLAC =
      lossless("flac", ChannelLayout.STEREO, 960_000L);

  private final TranscodeDecisionService decisionService =
      new TranscodeDecisionService(
          StreamingProperties.builder()
              .targetSegmentDuration(Duration.ofSeconds(6))
              .sessionTimeout(Duration.ofSeconds(60))
              .build(),
          new SimpleMeterRegistry());
  private final HlsPlaylistService service =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(Duration.ofSeconds(6))
              .sessionTimeout(Duration.ofSeconds(60))
              .build(),
          UploadBudgetFixture.OFF);

  @Test
  @DisplayName(
      "Should advertise the larger copied rendition's average and peak when a measured copy"
          + " carries two copied renditions")
  void shouldAdvertiseTheLargerCopiedRenditionsAverageAndPeakWhenAMeasuredCopyCarriesTwo() {
    var probe =
        copySource()
            .audioBytes(repeat(36, 48_000L))
            .audioPackets(repeat(36, 32L))
            .secondAudioBytes(repeat(36, 80_000L))
            .secondAudioPackets(repeat(36, 32L))
            .build()
            .probe();

    var playlist = multivariantPlaylist(copyWithRenditions(probe));

    var larger = bandwidthsOf(copyOfOneTrack(probe, 1));
    assertThat(larger).isNotEqualTo(bandwidthsOf(copyOfOneTrack(probe, 0)));
    assertThat(bandwidthsOf(playlist)).isEqualTo(larger);
  }

  @Test
  @DisplayName(
      "Should advertise one rendition's average and another's peak when each has the larger of"
          + " one")
  void shouldAdvertiseOneRenditionsAverageAndAnothersPeakWhenEachHasTheLargerOfOne() {
    var probe =
        copySource()
            .audioBytes(repeat(36, 60_000L))
            .audioPackets(repeat(36, 32L))
            .secondAudioBytes(concat(repeat(12, 30_000L), repeat(6, 150_000L), repeat(18, 30_000L)))
            .secondAudioPackets(repeat(36, 32L))
            .build()
            .probe();

    var playlist = multivariantPlaylist(copyWithRenditions(probe));

    var largerAverage = bandwidthsOf(copyOfOneTrack(probe, 0));
    var largerPeak = bandwidthsOf(copyOfOneTrack(probe, 1));
    assertThat(largerAverage.average()).isGreaterThan(largerPeak.average());
    assertThat(largerPeak.peak()).isGreaterThan(largerAverage.peak());
    assertThat(bandwidthsOf(playlist))
        .isEqualTo(new Bandwidths(largerPeak.peak(), largerAverage.average()));
  }

  @Test
  @DisplayName(
      "Should add the largest rendition's bitrate to each encoded variant when an encoded"
          + " rendition is larger than the default")
  void shouldAddTheLargestRenditionsBitrateToEachEncodedVariantWhenAnEncodedRenditionIsLarger() {
    var playlist =
        multivariantPlaylist(
            encodedLadder(
                new AudioRendition(1, encode("aac", ChannelLayout.STEREO, 128_000L)),
                new AudioRendition(2, encode("eac3", ChannelLayout.FIVE_POINT_ONE, 640_000L))));

    assertThat(playlist)
        .contains("BANDWIDTH=6768000,AVERAGE-BANDWIDTH=5640000,")
        .contains("BANDWIDTH=4368000,AVERAGE-BANDWIDTH=3640000,");
  }

  @Test
  @DisplayName("Should count an Opus encode at its rate plus 2 percent when it is a rendition")
  void shouldCountAnOpusEncodeAtItsRatePlus2PercentWhenItIsARendition() {
    var playlist =
        multivariantPlaylist(
            encodedLadder(
                new AudioRendition(1, copy("opus", 2, 160_000L)),
                new AudioRendition(2, encode("opus", ChannelLayout.FIVE_POINT_ONE, 448_000L))));

    assertThat(playlist)
        .contains("BANDWIDTH=6548352,AVERAGE-BANDWIDTH=5456960,")
        .contains("BANDWIDTH=4148352,AVERAGE-BANDWIDTH=3456960,");
  }

  // 48,000 × 10 × 6 = 2,880,000 b/s, plus 71 frames of 4,096 samples in 6 s: (64 + 71 × 16)
  // × 8 ÷ 6 = 1,600 b/s. The peak's 72 frames are each ⌈(4 × 23 + 16 × 6 × 4,096 + 3) ÷ 8⌉ =
  // 49,164 bytes: (72 × 49,164 + 64 + 72 × 16) × 8 ÷ 6 = 4,721,365.3 b/s.
  @Test
  @DisplayName(
      "Should add the ALAC encode's largest frames to each encoded variant's video with headroom"
          + " when an ALAC encode is a rendition")
  void
      shouldAddTheAlacEncodesLargestFramesToEachEncodedVariantsVideoWhenAnAlacEncodeIsARendition() {
    var alac = lossless("alac", ChannelLayout.FIVE_POINT_ONE, 2_880_000L);

    var playlist =
        multivariantPlaylist(
            encodedLadder(
                new AudioRendition(1, copy("alac", 2, 1_000_000L)), new AudioRendition(2, alac)));

    assertThat(playlist)
        .contains("BANDWIDTH=10721366,AVERAGE-BANDWIDTH=7881600,")
        .contains("BANDWIDTH=8321366,AVERAGE-BANDWIDTH=5881600,");
  }

  // The E-AC-3 encode peaks at 1.2 × 1,536,000 = 1,843,200 b/s, above the FLAC encode's 1,603,739.
  @Test
  @DisplayName(
      "Should add an encode's count with headroom to each encoded variant's video when it peaks"
          + " above a FLAC encode")
  void shouldAddAnEncodesCountWithHeadroomToEachEncodedVariantsVideoWhenItPeaksAboveAFlacEncode() {
    var playlist =
        multivariantPlaylist(
            encodedLadder(
                new AudioRendition(1, STEREO_16_BIT_FLAC),
                new AudioRendition(2, encode("eac3", ChannelLayout.FIVE_POINT_ONE, 1_536_000L))));

    assertThat(playlist)
        .contains("BANDWIDTH=7843200,AVERAGE-BANDWIDTH=6536000,")
        .contains("BANDWIDTH=5443200,AVERAGE-BANDWIDTH=4536000,");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedFlacDefaultsBesideAFlacEncode")
  @DisplayName(
      "Should advertise the larger of the copy's and the FLAC encode's average and peak when a"
          + " copied FLAC default sits beside a FLAC encode")
  void
      shouldAdvertiseTheLargerOfTheCopysAndTheFlacEncodesAverageAndPeakWhenACopiedFlacDefaultSitsBesideAFlacEncode(
          FlacBesideCopy copy) {
    var measured =
        copySource()
            .audioCodec("flac")
            .audioBytes(copy.audioBytes())
            .audioPackets(repeat(36, 12L))
            .build()
            .probe();
    var probe = withUnmeasuredAacTrack(measured);
    var session =
        StreamSessionFixture.abrSessionBuilder()
            .mediaProbe(probe)
            .transcodeDecision(
                withRenditions(
                    StreamSessionFixture.fullTranscodeDecision("h264"),
                    new AudioRendition(1, copy("flac", 2, copy.copyBitrate())),
                    new AudioRendition(2, STEREO_16_BIT_FLAC)))
            .build();

    var playlist = multivariantPlaylist(session);

    assertThat(playlist).contains(copy.fullHdBandwidths()).contains(copy.hdBandwidths());
  }

  // The FLAC encode counts 960,000 + 2,646 = 962,646 b/s and peaks at 1,603,739 b/s, as in
  // FlacEncodeBandwidthTest. A copy's 6 s segment spans 8 keyframe intervals with an audio frame
  // each side: (8 × (bytes + 16 × 12) + 64) × 8 ÷ 6.
  static Stream<FlacBesideCopy> copiedFlacDefaultsBesideAFlacEncode() {
    return Stream.of(
        FlacBesideCopy.builder()
            .scenario("the encode has the larger average and peak")
            .audioBytes(repeat(36, 100_000L))
            .copyBitrate(800_000L)
            .fullHdBandwidths("BANDWIDTH=7603739,AVERAGE-BANDWIDTH=5962646,")
            .hdBandwidths("BANDWIDTH=5203739,AVERAGE-BANDWIDTH=3962646,")
            .build(),
        FlacBesideCopy.builder()
            .scenario("the copy has the larger peak, at 2,082,133.3 b/s")
            .audioBytes(concat(repeat(12, 30_000L), repeat(6, 250_000L), repeat(18, 30_000L)))
            .copyBitrate(533_334L)
            .fullHdBandwidths("BANDWIDTH=8082134,AVERAGE-BANDWIDTH=5962646,")
            .hdBandwidths("BANDWIDTH=5682134,AVERAGE-BANDWIDTH=3962646,")
            .build());
  }

  // The copied FLAC track holds 1,125,000 bytes in each 1 s keyframe interval of its first 6 s and
  // 240,000 in the 24 s after, which a stream copy lists as one segment. The encode's first 6 s
  // segment holds at least five of those intervals: 7,500,000 b/s beside 5,000,000 b/s of video.
  @Test
  @DisplayName(
      "Should add a copied rendition's peak over the encode's segments to each encoded variant when"
          + " a stream copy's segments outlast them")
  void shouldAddACopiedRenditionsPeakOverTheEncodesSegmentsWhenAStreamCopysSegmentsOutlastThem() {
    var measured =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(30))
            .keyframeMillis(everySecond(7))
            .videoBytes(concat(repeat(6, 500_000L), List.of(12_000_000L)))
            .audioCodec("flac")
            .audioBytes(concat(repeat(6, 1_125_000L), List.of(240_000L)))
            .audioPackets(concat(repeat(6, 31L), List.of(744L)))
            .build()
            .probeFrom(StreamSessionFixture.defaultProbeBuilder().audioCodec("flac"));
    var copied = measured.audioStreams().getFirst();
    var encoded = ProbeFixture.audioStreamBuilder("pcm_s16le").index(copied.index() + 1).build();
    var streams = new ArrayList<StreamInfo>(measured.streams());
    streams.add(encoded);
    var session =
        StreamSessionFixture.abrSessionBuilder()
            .mediaProbe(measured.toBuilder().streams(streams).build())
            .transcodeDecision(
                withRenditions(
                    StreamSessionFixture.fullTranscodeDecision("h264"),
                    new AudioRendition(copied.index(), copy("flac", 2, 1_864_000L)),
                    new AudioRendition(encoded.index(), STEREO_16_BIT_FLAC)))
            .build();

    var fullHd = bandwidthsOf(session);

    assertThat(fullHd.peak()).isGreaterThanOrEqualTo(5_000_000L + 7_500_000L);
  }

  // Beside a copy, every rendition and every encoded lower variant lists the copy's segments. A
  // segment counts its own keyframe interval and each one beside it, because an audio frame can
  // cross its edge: (bytes + 16 × packets + 64) × 8 ÷ seconds.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWhoseSegmentsDifferFromTheTargetDuration")
  @DisplayName(
      "Should add a copied rendition's peak over the copy's segments to each encoded lower variant"
          + " when it sits beside a FLAC encode")
  void shouldAddACopiedRenditionsPeakOverTheCopysSegmentsToEachLowerVariantBesideAFlacEncode(
      CopySegments copy) {
    var probe = withUnmeasuredAacTrack(copy.source().probe());
    var session =
        StreamSessionFixture.copyLadderSessionBuilder()
            .mediaProbe(probe)
            .transcodeDecision(
                withRenditions(
                        StreamSessionFixture.copyLadderSessionBuilder()
                            .build()
                            .getTranscodeDecision(),
                        new AudioRendition(1, copy("flac", 2, 1_000_000L)),
                        new AudioRendition(2, STEREO_16_BIT_FLAC))
                    .toBuilder()
                    .videoSource(probe.videoPlaybackFacts())
                    .build())
            .build();

    var audioPeaks = audioPeaksOfTheEncodedVariants(session);

    assertThat(audioPeaks).hasSameSizeAs(session.getVariants()).containsOnly(copy.audioPeak());
  }

  static Stream<CopySegments> copiesWhoseSegmentsDifferFromTheTargetDuration() {
    return Stream.of(
        // The second segment, 7,000,000 bytes in 10 s. A 6 s segment would count at least the
        // 5,000,000 bytes of its keyframe interval, 6,666,667 b/s.
        CopySegments.builder()
            .scenario("the copy's 10 s segments outlast the target duration")
            .source(
                flacSource()
                    .duration(Duration.ofSeconds(30))
                    .keyframeMillis(List.of(0L, 10_000L, 20_000L))
                    .audioBytes(List.of(1_000_000L, 5_000_000L, 1_000_000L))
                    .build())
            .audioPeak(5_603_892L)
            .build(),
        // The last segment, 2,100,000 bytes in 4 s. A 6 s segment would count them at 2,800,000
        // b/s, which is less than the 4,000,000 b/s that the last segment really holds.
        CopySegments.builder()
            .scenario("the copy's last segment holds 4 s")
            .source(
                flacSource()
                    .duration(Duration.ofSeconds(18))
                    .keyframeMillis(List.of(0L, 7_000L, 14_000L))
                    .audioBytes(List.of(100_000L, 100_000L, 2_000_000L))
                    .build())
            .audioPeak(4_206_528L)
            .build());
  }

  // The 10 Mb/s container holds the 5 Mb/s copied video and the copied FLAC track, whose bitrate
  // the probe does not know, so the copy averages 10,000,000 b/s with the track at up to 5,000,000
  // b/s. With headroom the track peaks at 6,000,000 b/s, above the FLAC encode's 1,603,739 b/s.
  @Test
  @DisplayName(
      "Should peak a copied rendition at its share of the container bitrate with headroom when the"
          + " probe does not know its bitrate beside a FLAC encode")
  void
      shouldPeakACopiedRenditionAtItsShareOfTheContainerBitrateWithHeadroomWhenTheProbeDoesNotKnowItsBitrateBesideAFlacEncode() {
    var source =
        StreamSessionFixture.defaultProbeBuilder()
            .bitrate(10_000_000L)
            .audioCodec("flac")
            .audioChannels(OptionalInt.of(2))
            .audioBitrate(OptionalLong.empty());
    var video =
        ProbeFixture.videoStreamBuilder(source.build())
            .bitrate(OptionalLong.of(5_000_000L))
            .build();
    var copied =
        ProbeFixture.audioStreamBuilder("flac")
            .index(video.index() + 1)
            .channels(OptionalInt.of(2))
            .bitrate(OptionalLong.empty())
            .build();
    var encoded = ProbeFixture.audioStreamBuilder("pcm_s16le").index(video.index() + 2).build();
    var probe = source.streams(List.of(video, copied, encoded)).build();

    var playlist =
        multivariantPlaylist(
            copySession(
                probe,
                withRenditions(
                    StreamSessionFixture.remuxDecisionBuilder().build(),
                    new AudioRendition(copied.index(), copy("flac", 2, 384_000L)),
                    new AudioRendition(encoded.index(), STEREO_16_BIT_FLAC))));

    assertThat(playlist).contains("BANDWIDTH=12000000,AVERAGE-BANDWIDTH=10000000,");
  }

  // Only the copied FLAC track is measured, peaking at 808,107 b/s, so the copy's average still
  // reads the 10 Mb/s container and counts the track at its 5,000,000 b/s share. With headroom the
  // share peaks at 6,000,000 b/s, above the measured peak and the FLAC encode's 1,603,739 b/s.
  @Test
  @DisplayName(
      "Should peak a copied rendition at no less than its share of the copy's average with headroom"
          + " when only its audio is measured beside a FLAC encode")
  void shouldPeakACopiedRenditionAtNoLessThanItsShareWhenOnlyItsAudioIsMeasuredBesideAFlacEncode() {
    var measured =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(12))
            .keyframeMillis(List.of(0L, 6_000L))
            .videoBytes(List.of(3_750_000L, 3_750_000L))
            .audioCodec("flac")
            .audioBytes(List.of(300_000L, 300_000L))
            .audioPackets(List.of(188L, 188L))
            .build()
            .probeFrom(
                StreamSessionFixture.defaultProbeBuilder()
                    .bitrate(10_000_000L)
                    .audioCodec("flac")
                    .audioBitrate(OptionalLong.empty()));
    var video =
        measured.streams().getFirst().toBuilder().bitrate(OptionalLong.of(5_000_000L)).build();
    var copied =
        measured.audioStreams().getFirst().toBuilder().bitrate(OptionalLong.empty()).build();
    var encoded = ProbeFixture.audioStreamBuilder("pcm_s16le").index(copied.index() + 1).build();
    var measurements = measured.streamMeasurements().orElseThrow();
    var probe =
        measured.toBuilder()
            .streams(List.of(video, copied, encoded))
            .streamMeasurements(
                Optional.of(
                    new StreamMeasurements(
                        measurements.source(),
                        measurements.streams().stream()
                            .filter(stream -> stream.streamIndex() == copied.index())
                            .toList())))
            .build();

    var playlist =
        multivariantPlaylist(
            copySession(
                probe,
                withRenditions(
                    StreamSessionFixture.remuxDecisionBuilder().build(),
                    new AudioRendition(copied.index(), copy("flac", 2, 400_000L)),
                    new AudioRendition(encoded.index(), STEREO_16_BIT_FLAC))));

    assertThat(playlist).contains("BANDWIDTH=12000000,AVERAGE-BANDWIDTH=10000000,");
  }

  @Test
  @DisplayName(
      "Should keep the copied audio peak at its count with headroom when only video is measured")
  void shouldKeepTheCopiedAudioPeakAtItsCountWithHeadroomWhenOnlyVideoIsMeasured() {
    var rendition = CopyMediaPlaylistFixture.unmeasuredAudioBesideMeasuredVideo();
    var playlist =
        multivariantPlaylist(
            copySession(
                rendition.probe(),
                withRenditions(
                    StreamSessionFixture.remuxDecisionBuilder().build(),
                    new AudioRendition(1, rendition.decision()),
                    new AudioRendition(2, STEREO_16_BIT_FLAC))));

    assertThat(playlist).contains("BANDWIDTH=8804507,AVERAGE-BANDWIDTH=6963286,");
  }

  // The copied FLAC track holds 1,125,000 bytes a second in its first and last 5 s only, so it
  // counts 2,957,420 b/s. Each run the peak reads spans the 19 s segment and one loud end at most.
  @Test
  @DisplayName(
      "Should keep each encoded variant's peak at no less than its average when a copied"
          + " rendition's measured peak falls below its count beside a FLAC encode")
  void shouldKeepEachEncodedVariantsPeakAtItsAverageWhenACopiedRenditionPeaksBelowItsCount() {
    var measured =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(31))
            .keyframeMillis(
                List.of(
                    0L, 1_000L, 2_000L, 3_000L, 4_000L, 5_000L, 6_000L, 25_000L, 26_000L, 27_000L,
                    28_000L, 29_000L, 30_000L))
            .videoBytes(concat(repeat(6, 500_000L), List.of(9_500_000L), repeat(6, 500_000L)))
            .audioCodec("flac")
            .audioBytes(
                concat(
                    repeat(5, 1_125_000L),
                    List.of(10_000L, 190_000L, 10_000L),
                    repeat(5, 1_125_000L)))
            .audioPackets(concat(repeat(6, 31L), List.of(594L), repeat(6, 31L)))
            .build()
            .probeFrom(StreamSessionFixture.defaultProbeBuilder().audioCodec("flac"));
    var copied = measured.audioStreams().getFirst();
    var encoded = ProbeFixture.audioStreamBuilder("pcm_s16le").index(copied.index() + 1).build();
    var streams = new ArrayList<StreamInfo>(measured.streams());
    streams.add(encoded);
    var session =
        StreamSessionFixture.abrSessionBuilder()
            .mediaProbe(measured.toBuilder().streams(streams).build())
            .transcodeDecision(
                withRenditions(
                    StreamSessionFixture.fullTranscodeDecision("h264"),
                    new AudioRendition(copied.index(), copy("flac", 8, 2_957_420L)),
                    new AudioRendition(encoded.index(), STEREO_16_BIT_FLAC)))
            .build();

    var bandwidths = everyBandwidths(multivariantPlaylist(session));

    assertThat(bandwidths)
        .hasSize(2)
        .allSatisfy(
            variant -> assertThat(variant.peak()).isGreaterThanOrEqualTo(variant.average()));
  }

  // Segment 0's video costs 133,003,552 bytes with its framing and heap. Each AC-3 track adds
  // 616,904: 601,000 bytes in 110 frames, as the segment's audio reaches a frame into interval 1.
  @ParameterizedTest(name = "audio renditions delivered: {0}")
  @CsvSource({"false, REMUX", "true, VIDEO_TRANSCODE"})
  @DisplayName(
      "Should count every copied rendition's segment against the segment cap when a worker"
          + " delivers audio renditions")
  void shouldCountEveryCopiedRenditionsSegmentAgainstTheSegmentCapWhenAWorkerDeliversRenditions(
      boolean audioRenditionsDeliverable, TranscodeMode expectedMode) {
    var source =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(12))
            .keyframeMillis(List.of(0L, 6_000L))
            .videoBytes(List.of(133_000_000L, 1_000L))
            .audioBytes(List.of(600_000L, 1_000L))
            .audioPackets(List.of(100L, 10L))
            .secondAudioBytes(List.of(600_000L, 1_000L))
            .secondAudioPackets(List.of(100L, 10L))
            .build()
            .probeFrom(StreamSessionFixture.defaultProbeBuilder().audioCodec("ac3"));

    var decision =
        decisionService
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(source)
                    .capabilityDeclaration(declaring(upTo(AudioCodec.AC3, 6)))
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(audioRenditionsDeliverable)
                    .build())
            .orElseThrow();

    assertThat(decision.transcodeMode()).isEqualTo(expectedMode);
    assertThat(decision.reasons().contains(DecisionReason.SEGMENT_EXCEEDS_CAP))
        .isEqualTo(audioRenditionsDeliverable);
  }

  // Each FLAC track is encoded to stereo AAC at 128,000 b/s beside the container's 8,132,609 b/s.
  // Over the 64 s segment, twice 8,388,608 b/s comes to the 128 MiB segment cap (ADR 0037).
  @ParameterizedTest(name = "audio renditions delivered: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should count every encoded rendition in an unmeasured segment's estimate when a worker"
          + " delivers audio renditions")
  void shouldCountEveryEncodedRenditionInAnUnmeasuredSegmentsEstimateWhenAWorkerDeliversRenditions(
      boolean audioRenditionsDeliverable) {
    var source =
        StreamSessionFixture.defaultProbeBuilder()
            .duration(Duration.ofSeconds(74))
            .keyframes(new KeyframeKnowledge.Known(StreamMeasurementFixture.positions(900_000)))
            .audioCodec("flac")
            .streams(
                List.of(
                    ProbeFixture.audioStreamBuilder("flac").index(1).isDefault(true).build(),
                    ProbeFixture.audioStreamBuilder("flac").index(2).build()))
            .bitrate(8_388_609L - 256_000L)
            .build();

    var decision =
        decisionService
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(source)
                    .capabilityDeclaration(declaring())
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(audioRenditionsDeliverable)
                    .build())
            .orElseThrow();

    assertThat(decision.transcodeMode().copiesVideo()).isNotEqualTo(audioRenditionsDeliverable);
    assertThat(decision.reasons().contains(DecisionReason.SEGMENT_EXCEEDS_CAP))
        .isEqualTo(audioRenditionsDeliverable);
  }

  // The 48 kHz stereo track is encoded to FLAC at 960,000 b/s beside the container's 7,428,608 b/s,
  // which reaches the 8,388,608 b/s cap rate exactly; its 2,646 b/s of framing takes it over.
  @ParameterizedTest(name = "audio renditions delivered: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should refuse the video copy when a FLAC-encoded default track's framing takes an"
          + " unmeasured segment over the cap")
  void
      shouldRefuseTheVideoCopyWhenAFlacEncodedDefaultTracksFramingTakesAnUnmeasuredSegmentOverTheCap(
          boolean audioRenditionsDeliverable) {
    var source =
        StreamSessionFixture.defaultProbeBuilder()
            .duration(Duration.ofSeconds(74))
            .keyframes(new KeyframeKnowledge.Known(StreamMeasurementFixture.positions(900_000)))
            .audioCodec("pcm_s16le")
            .streams(
                List.of(
                    english("pcm_s16le", STEREO)
                        .index(1)
                        .isDefault(true)
                        .bitDepth(OptionalInt.of(16))
                        .build()))
            .bitrate(8_388_608L - 960_000L)
            .build();

    var decision =
        decisionService
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(source)
                    .capabilityDeclaration(declaring(upTo(AudioCodec.FLAC, 2)))
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(audioRenditionsDeliverable)
                    .build())
            .orElseThrow();

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).contains(DecisionReason.SEGMENT_EXCEEDS_CAP);
  }

  // The Opus default ends a segment before the video, so its rendition is encoded to Opus at
  // 160,000 b/s, which beside the container's 8,228,608 b/s reaches the 8,388,608 b/s cap rate
  // exactly; the encode's 2 % margin takes it over.
  @Test
  @DisplayName(
      "Should refuse the video copy when an early-ending Opus default track's encode margin takes"
          + " an unmeasured segment over the cap")
  void
      shouldRefuseTheVideoCopyWhenAnEarlyEndingOpusDefaultTracksEncodeMarginTakesAnUnmeasuredSegmentOverTheCap() {
    var base =
        StreamSessionFixture.defaultProbeBuilder()
            .duration(Duration.ofSeconds(74))
            .keyframes(new KeyframeKnowledge.Known(StreamMeasurementFixture.positions(900_000)))
            .audioCodec("opus")
            .bitrate(8_388_608L - 160_000L);
    var video =
        ProbeFixture.videoStreamBuilder(base.build())
            .endTime(Optional.of(Duration.ofSeconds(74)))
            .build();
    var opus =
        english("opus", STEREO)
            .index(video.index() + 1)
            .isDefault(true)
            .endTime(Optional.of(Duration.ofSeconds(68)))
            .build();

    var decision =
        decisionService
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(base.streams(List.of(video, opus)).build())
                    .capabilityDeclaration(declaring(upTo(AudioCodec.OPUS, 2)))
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(true)
                    .build())
            .orElseThrow();

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).contains(DecisionReason.SEGMENT_EXCEEDS_CAP);
  }

  // Both AC-3 tracks are copied at 640,000 b/s. Beside 7,747,608 b/s of video the second copy takes
  // the estimate from 8,387,608 to 9,027,608 b/s, over the cap; without the video's own bitrate,
  // the container's 8,387,608 b/s already holds both copies.
  @ParameterizedTest(name = "copied video's bitrate known: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should count a copied rendition in an unmeasured segment's estimate only when the copied"
          + " video's bitrate is known")
  void shouldCountACopiedRenditionInAnUnmeasuredSegmentsEstimateOnlyWhenTheVideoBitrateIsKnown(
      boolean videoBitrateKnown) {
    var probe =
        StreamSessionFixture.defaultProbeBuilder()
            .duration(Duration.ofSeconds(74))
            .keyframes(new KeyframeKnowledge.Known(StreamMeasurementFixture.positions(900_000)))
            .audioCodec("ac3")
            .bitrate(8_387_608L)
            .build();
    var videoBitrate = videoBitrateKnown ? OptionalLong.of(7_747_608L) : OptionalLong.empty();
    var source =
        probe.toBuilder()
            .streams(
                List.of(
                    ProbeFixture.videoStreamBuilder(probe).bitrate(videoBitrate).build(),
                    ac3Track(1).isDefault(true).build(),
                    ac3Track(2).build()))
            .build();

    var decision =
        decisionService
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(source)
                    .capabilityDeclaration(declaring(upTo(AudioCodec.AC3, 6)))
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(true)
                    .build())
            .orElseThrow();

    assertThat(decision.transcodeMode().copiesVideo()).isNotEqualTo(videoBitrateKnown);
    assertThat(decision.reasons().contains(DecisionReason.SEGMENT_EXCEEDS_CAP))
        .isEqualTo(videoBitrateKnown);
  }

  // At 48 kHz, 6 s holds 120 FLAC or 71 ALAC frames. The 960,000 b/s of stereo adds
  // (64 + 16 × frames) × 8 ÷ 6 b/s of framing, rounded up.
  @ParameterizedTest(name = "{0} at {1} bits")
  @CsvSource({"FLAC, 16, 962646", "FLAC, 24, 962646", "ALAC, 16, 961600", "ALAC, 24, 961600"})
  @DisplayName("Should offer the 480p tier when the maximum covers the framed stereo encode")
  void shouldOfferThe480pTierWhenTheMaximumCoversTheFramedStereoEncode(
      AudioCodec codec, int depth, int audioCost) {
    var limit = 1_500_000 + audioCost;
    var exact = stereoEncode(codec, depth, limit);
    var below = stereoEncode(codec, depth, limit - 1);

    var encode = renditionsOf(exact).renditions().getLast().decision();
    assertThat(encode.codec()).isEqualTo(codec.probedName());
    assertThat(encode.writtenSamples()).contains(new WrittenSamples(48_000, depth));
    assertThat(encode.bitrate()).isEqualTo(960_000L);
    assertThat(exact.getVariants()).extracting(QualityVariant::label).contains("480p");
    assertThat(averageBandwidths(multivariantPlaylist(exact))).contains((long) limit);
    assertThat(below.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"FLAC, 962646", "ALAC, 961600"})
  @DisplayName(
      "Should step to AAC when the framed stereo encode leaves one bit too little for 360p")
  void shouldStepToAacWhenTheFramedStereoEncodeLeavesOneBitTooLittleFor360p(
      AudioCodec codec, int audioCost) {
    var limit = 800_000 + audioCost;
    var exact = stereoEncode(codec, 24, limit);
    var below = stereoEncode(codec, 24, limit - 1);

    assertThat(averageBandwidths(multivariantPlaylist(exact))).containsExactly((long) limit);
    var renditions = renditionsOf(exact).renditions();
    assertThat(renditions).hasSize(2);
    var copy = renditions.getFirst().decision();
    assertThat(copy.mode()).isEqualTo(AudioMode.COPY);
    assertThat(copy.channels()).isEqualTo(6);
    assertThat(copy.bitrate()).isEqualTo(961_000L);
    assertThat(renditions.getLast().decision().codec()).isEqualTo(codec.probedName());
    assertThat(renditionsOf(below).renditions().getLast().decision().codec()).isEqualTo("aac");
    assertThat(below.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
  }

  // The 5.1 copy would step to E-AC-3. Framing puts the stereo encode above the copy's
  // 961 kb/s, so the stereo track sets the step instead.
  private static StreamSession stereoEncode(AudioCodec codec, int depth, int limit) {
    var rig = new AudioSessionRig();
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    return rig.createSession(
        sessionWith(
                english(codec.probedName(), SURROUND)
                    .isDefault(true)
                    .bitrate(OptionalLong.of(961_000)),
                english("truehd", STEREO)
                    .language(Optional.of("fre"))
                    .bitDepth(OptionalInt.of(depth)))
            .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .declaration(declaring(upTo(codec, 6), upTo(AudioCodec.EAC3, 6)))
            .options(StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(limit)));
  }

  // The 48 kHz stereo track becomes FLAC at 16 bits, 960,000 b/s, which fits beside 5,000,000
  // b/s of copied video only without its 2,646 b/s of framing.
  @ParameterizedTest(name = "audio renditions delivered: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should advertise at most the maximum bitrate when a FLAC encode's framing would take the"
          + " copy over it")
  void shouldAdvertiseAtMostTheMaximumBitrateWhenAFlacEncodesFramingWouldTakeTheCopyOverIt(
      boolean audioRenditionsDeliverable) {
    var rig = new AudioSessionRig();
    rig.transcodeExecutor().setDeliversAudioRenditions(audioRenditionsDeliverable);

    var session =
        rig.createSession(
            sessionWith(english("pcm_s16le", STEREO).isDefault(true).bitDepth(OptionalInt.of(16)))
                .videoBitrate(OptionalLong.of(5_000_000))
                .declaration(declaring(upTo(AudioCodec.FLAC, 2)))
                .options(
                    StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(5_962_645)));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(averageBandwidths(multivariantPlaylist(session)))
        .isNotEmpty()
        .allSatisfy(average -> assertThat(average).isLessThanOrEqualTo(5_962_645L));
  }

  // Beside the French track's AAC 5.1 encode at 384 kb/s, the 480p tier's 1,500 kb/s exceeds the
  // 1,800 kb/s maximum, which it fits beside the default track's AAC stereo copy.
  @Test
  @DisplayName(
      "Should leave out each tier that the largest rendition takes over the maximum bitrate when"
          + " the video is encoded")
  void shouldLeaveOutEachTierThatTheLargestRenditionTakesOverTheMaximumWhenTheVideoIsEncoded() {
    var rig = new AudioSessionRig();
    rig.transcodeExecutor().setDeliversAudioRenditions(true);

    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true).bitrate(OptionalLong.of(128_000)),
                    english("eac3", SURROUND)
                        .language(Optional.of("fre"))
                        .bitrate(OptionalLong.of(640_000)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .declaration(declaring(upTo(AudioCodec.AAC, 6)))
                .options(
                    StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(1_800_000)));

    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
    assertThat(averageBandwidths(multivariantPlaylist(session)))
        .isNotEmpty()
        .allSatisfy(average -> assertThat(average).isLessThanOrEqualTo(1_800_000L));
  }

  private String multivariantPlaylist(StreamSession session) {
    return service.generateMultivariantPlaylist(session, "t");
  }

  private Bandwidths bandwidthsOf(StreamSession session) {
    return bandwidthsOf(multivariantPlaylist(session));
  }

  private static Bandwidths bandwidthsOf(String playlist) {
    var matcher = BANDWIDTHS.matcher(playlist);
    assertThat(matcher.find()).isTrue();
    return new Bandwidths(Long.parseLong(matcher.group(1)), Long.parseLong(matcher.group(2)));
  }

  private static List<Bandwidths> everyBandwidths(String playlist) {
    return BANDWIDTHS
        .matcher(playlist)
        .results()
        .map(
            match -> new Bandwidths(Long.parseLong(match.group(1)), Long.parseLong(match.group(2))))
        .toList();
  }

  // The copy's entry comes first. An encoded variant's video peaks 20 percent above its bitrate.
  private List<Long> audioPeaksOfTheEncodedVariants(StreamSession copy) {
    var encoded = everyBandwidths(multivariantPlaylist(copy)).stream().skip(1).toList();
    return IntStream.range(0, encoded.size())
        .mapToObj(index ->
            encoded.get(index).peak() - copy.getVariants().get(index).videoBitrate() * 120 / 100)
        .toList();
  }

  private static List<Long> averageBandwidths(String playlist) {
    return everyBandwidths(playlist).stream().map(Bandwidths::average).toList();
  }

  private static StreamMeasurementFixture.CopySource.CopySourceBuilder flacSource() {
    return StreamMeasurementFixture.CopySource.builder()
        .videoBytes(repeat(3, 1_000_000L))
        .audioCodec("flac")
        .audioPackets(repeat(3, 100L));
  }

  private static StreamMeasurementFixture.CopySource.CopySourceBuilder copySource() {
    return StreamMeasurementFixture.CopySource.builder()
        .duration(Duration.ofSeconds(36))
        .keyframeMillis(everySecond(36))
        .videoBytes(concat(repeat(12, 50_000L), repeat(6, 150_000L), repeat(18, 50_000L)));
  }

  // The source's two copied AC-3 tracks, each its own rendition, the first the default.
  private static StreamSession copyWithRenditions(MediaProbe probe) {
    var tracks = probe.audioStreams();
    return copySession(
        probe,
        withRenditions(
            StreamSessionFixture.remuxDecisionBuilder().build(),
            new AudioRendition(tracks.get(0).index(), ac3Copy()),
            new AudioRendition(tracks.get(1).index(), ac3Copy())));
  }

  // The same copy, multiplexed with one of the source's audio tracks alone.
  private static StreamSession copyOfOneTrack(MediaProbe probe, int track) {
    var withTrack = probe.withSessionAudioStream(probe.audioStreams().get(track));
    return copySession(
        withTrack, StreamSessionFixture.remuxDecisionBuilder().audioDecision(ac3Copy()).build());
  }

  private static StreamSession copySession(MediaProbe probe, TranscodeDecision decision) {
    return StreamSessionFixture.defaultSessionBuilder()
        .mediaProbe(probe)
        .transcodeDecision(decision.toBuilder().videoSource(probe.videoPlaybackFacts()).build())
        .build();
  }

  // The 1080p variant at 5,000,000 b/s and the 720p variant at 3,000,000 b/s.
  private static StreamSession encodedLadder(AudioRendition... renditions) {
    var source = StreamSessionFixture.defaultProbeBuilder();
    var streams =
        Stream.concat(
                Stream.of(ProbeFixture.videoStreamBuilder(source.build()).build()),
                Arrays.stream(renditions).map(AudioRenditionBandwidthTest::probedTrackOf))
            .toList();
    return StreamSessionFixture.abrSessionBuilder()
        .mediaProbe(source.streams(streams).build())
        .transcodeDecision(
            withRenditions(StreamSessionFixture.fullTranscodeDecision("h264"), renditions))
        .build();
  }

  private static TranscodeDecision withRenditions(
      TranscodeDecision decision, AudioRendition... renditions) {
    return decision.withAudioDecision(renditions[0].decision()).toBuilder()
        .audioDelivery(
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(renditions[0].streamIndex())
                .renditions(List.of(renditions))
                .replacementAudioTrackStreamIndexes(List.of())
                .build())
        .build();
  }

  private static StreamInfo probedTrackOf(AudioRendition rendition) {
    var decision = rendition.decision();
    return ProbeFixture.audioStreamBuilder(decision.codec())
        .index(rendition.streamIndex())
        .channels(OptionalInt.of(decision.channels()))
        .bitrate(OptionalLong.of(decision.bitrate()))
        .build();
  }

  private static MediaProbe withUnmeasuredAacTrack(MediaProbe probe) {
    var streams = new ArrayList<StreamInfo>(probe.streams());
    streams.add(ProbeFixture.audioStreamBuilder("aac").index(streams.size()).build());
    return probe.toBuilder().streams(streams).build();
  }

  private static StreamInfo.StreamInfoBuilder ac3Track(int index) {
    return ProbeFixture.audioStreamBuilder("ac3")
        .index(index)
        .channels(OptionalInt.of(6))
        .bitrate(OptionalLong.of(640_000L));
  }

  private static AudioDecision ac3Copy() {
    return copy("ac3", 6, 640_000L).toBuilder().sourceCodecString(Optional.of("ac-3")).build();
  }

  private static AudioDecision copy(String codec, int channels, long bitrate) {
    return AudioDecision.builder()
        .mode(AudioMode.COPY)
        .codec(codec)
        .channels(channels)
        .bitrate(bitrate)
        .sourceCodecString(Optional.of(codec))
        .build();
  }

  private static AudioDecision encode(String codec, ChannelLayout layout, long bitrate) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout))
        .bitrate(bitrate)
        .build();
  }

  // 16-bit samples at 48 kHz.
  private static AudioDecision lossless(String codec, ChannelLayout layout, long bitrate) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(new WrittenSamples(48_000, 16)))
        .bitrate(bitrate)
        .build();
  }

  private record Bandwidths(long peak, long average) {}

  @Builder
  record CopySegments(
      @NonNull String scenario,
      @NonNull StreamMeasurementFixture.CopySource source,
      long audioPeak) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  record FlacBesideCopy(
      @NonNull String scenario,
      @NonNull List<Long> audioBytes,
      long copyBitrate,
      @NonNull String fullHdBandwidths,
      @NonNull String hdBandwidths) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
