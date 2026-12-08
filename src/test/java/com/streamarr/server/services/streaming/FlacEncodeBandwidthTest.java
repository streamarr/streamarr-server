package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamMeasurementFixture.concat;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.everySecond;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.repeat;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.Optional;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What an unmeasured FLAC encode counts in the multivariant playlist (#503): 65 % of its PCM
 * bitrate on average, and at its peak each of a 6 s segment's 120 frames and one more at the
 * largest size that FFmpeg writes. Both add 64 bytes of framing for each segment and 16 for each
 * frame.
 */
@Tag("UnitTest")
@DisplayName("FLAC Encode Bandwidth Tests")
class FlacEncodeBandwidthTest {

  // 998,400 + (64 + 120 × 16) × 8 / 6 = 1,001,045.3 b/s on average. Each frame of 2,400 samples is
  // at most 16 + 2 × 3 + 33 × 2,400 / 8 + 2 = 9,924 bytes, with the side channel's extra bit, so
  // the peak is (121 × 9,924 + 64 + 121 × 16) × 8 / 6 = 1,603,738.7 b/s.
  private static final AudioDecision STEREO_16_BIT_FLAC =
      flacEncode(ChannelLayout.STEREO, new WrittenSamples(48_000, 16), 998_400L);

  private final HlsPlaylistService service =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(Duration.ofSeconds(6))
              .sessionTimeout(Duration.ofSeconds(60))
              .build());

  // The 1080p variant's 5,000,000 b/s of video advertise 6,000,000 b/s with headroom, and the 720p
  // variant's 3,000,000 b/s 3,600,000.
  @Test
  @DisplayName(
      "Should add the FLAC encode's peak to each encoded variant's video with headroom when the"
          + " session encodes FLAC")
  void
      shouldAddTheFlacEncodesPeakToEachEncodedVariantsVideoWithHeadroomWhenTheSessionEncodesFlac() {
    var playlist = multivariantPlaylist(encodedLadder(STEREO_16_BIT_FLAC));

    assertThat(playlist)
        .contains("BANDWIDTH=7603739,AVERAGE-BANDWIDTH=6001046,")
        .contains("BANDWIDTH=5203739,AVERAGE-BANDWIDTH=4001046,");
  }

  // FFmpeg's largest FLAC frame (flac_get_max_frame_size): a 16-byte header, (bit depth + 14) ÷ 8
  // bytes of subframe header for each channel, the samples, and a 2-byte footer. A stereo sample
  // takes one more bit, for the side channel. The 1080p variant adds 6,000,000 b/s of video.

  @ParameterizedTest(name = "{0}")
  @MethodSource("unmeasuredFlacEncodes")
  @DisplayName(
      "Should count each frame of the peak at the largest frame that FFmpeg writes when the FLAC"
          + " encode has no measurement")
  void
      shouldCountEachFrameOfThePeakAtTheLargestFrameThatFfmpegWritesWhenTheFlacEncodeHasNoMeasurement(
          UnmeasuredFlacEncode encode) {
    var audio = flacEncode(encode.layout(), encode.samples(), encode.bitrate());

    var playlist = multivariantPlaylist(encodedLadder(audio));

    assertThat(playlist).contains(encode.variant());
  }

  static Stream<UnmeasuredFlacEncode> unmeasuredFlacEncodes() {
    return Stream.of(
        // 16 + 2 × 4 + 49 × 2,400 / 8 + 2 = 14,726 bytes, which peak at 2,378,461.3 b/s.
        UnmeasuredFlacEncode.builder()
            .layout(ChannelLayout.STEREO)
            .samples(new WrittenSamples(48_000, 24))
            .bitrate(1_497_600L)
            .variant("BANDWIDTH=8378462,AVERAGE-BANDWIDTH=6500246,")
            .build(),
        // Frames of 400 samples: 16 + 3 + 6,400 / 8 + 2 = 821 bytes, which peak at 135,121.3 b/s.
        // The PCM bitrate, 128,000 b/s, would count 774,400 bits of the 121 frames' 794,728.
        UnmeasuredFlacEncode.builder()
            .layout(ChannelLayout.MONO)
            .samples(new WrittenSamples(8_000, 16))
            .bitrate(83_200L)
            .variant("BANDWIDTH=6135122,AVERAGE-BANDWIDTH=5085846,")
            .build(),
        // 16 + 6 × 4 + 345,600 / 8 + 2 = 43,242 bytes, which peak at 6,979,042.7 b/s.
        UnmeasuredFlacEncode.builder()
            .layout(ChannelLayout.FIVE_POINT_ONE_SIDE)
            .samples(new WrittenSamples(48_000, 24))
            .bitrate(4_492_800L)
            .variant("BANDWIDTH=12979043,AVERAGE-BANDWIDTH=9495446,")
            .build(),
        // Frames of 2,205 samples: 16 + 2 × 3 + 72,765 / 8 rounded up + 2 = 9,120 bytes, which
        // peak at 1,474,026.7 b/s.
        UnmeasuredFlacEncode.builder()
            .layout(ChannelLayout.STEREO)
            .samples(new WrittenSamples(44_100, 16))
            .bitrate(917_280L)
            .variant("BANDWIDTH=7474027,AVERAGE-BANDWIDTH=5919926,")
            .build());
  }

  // The probe knows no bitrate for the copied video, so the container's 5,000,000 b/s stands in for
  // the copy without its audio.
  @Test
  @DisplayName(
      "Should add the FLAC encode's peak to the copy without its audio with headroom when the copy"
          + " has no measured peak")
  void
      shouldAddTheFlacEncodesPeakToTheCopyWithoutItsAudioWithHeadroomWhenTheCopyHasNoMeasuredPeak() {
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .transcodeDecision(
                StreamSessionFixture.remuxDecisionBuilder()
                    .audioDecision(STEREO_16_BIT_FLAC)
                    .build())
            .build();

    var playlist = multivariantPlaylist(session);

    assertThat(playlist).contains("BANDWIDTH=7603739,AVERAGE-BANDWIDTH=6001046,");
  }

  // Segment 2 of the measured copy holds 902,400 video bytes, 1,203,200 b/s. On average, the copy
  // delivers 2,414,400 video bytes and the FLAC encode's 720 frames of framing and 384 bytes of
  // track framing over 36 s, 539,178.7 b/s, beside the encode's own count.
  @ParameterizedTest(name = "{0}")
  @MethodSource("measuredCopiesBesideAFlacEncode")
  @DisplayName(
      "Should add the FLAC encode's largest frames to each segment of a measured copy when the copy"
          + " has a measured peak")
  void shouldAddTheFlacEncodesLargestFramesToEachSegmentOfAMeasuredCopyWhenTheCopyHasAMeasuredPeak(
      MeasuredCopy copy) {
    var source =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(36))
            .keyframeMillis(everySecond(36))
            .videoBytes(concat(repeat(12, 50_000L), repeat(6, 150_000L), repeat(18, 50_000L)))
            .build();
    var probe = source.probe();
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .mediaProbe(probe)
            .transcodeDecision(
                StreamSessionFixture.remuxDecisionBuilder()
                    .videoSource(probe.videoPlaybackFacts())
                    .audioDecision(copy.audio())
                    .build())
            .build();

    var playlist = multivariantPlaylist(session);

    assertThat(playlist).contains(copy.variant());
  }

  static Stream<MeasuredCopy> measuredCopiesBesideAFlacEncode() {
    return Stream.of(
        // 1,203,200 + 1,603,738.7 b/s at the peak, and 539,178.7 + 998,400 b/s on average.
        MeasuredCopy.builder()
            .scenario("stereo at 48 kHz and 16 bits")
            .audio(STEREO_16_BIT_FLAC)
            .variant("BANDWIDTH=2806939,AVERAGE-BANDWIDTH=1537579,")
            .build(),
        // 121 frames of 821 bytes: 1,203,200 + 135,121.3 b/s at the peak, and 539,178.7 + 83,200
        // b/s on average.
        MeasuredCopy.builder()
            .scenario("mono at 8 kHz and 16 bits")
            .audio(flacEncode(ChannelLayout.MONO, new WrittenSamples(8_000, 16), 83_200L))
            .variant("BANDWIDTH=1338322,AVERAGE-BANDWIDTH=622379,")
            .build());
  }

  private String multivariantPlaylist(StreamSession session) {
    return service.generateMultivariantPlaylist(session, "t");
  }

  // The 1080p variant at 5,000,000 b/s and the 720p variant at 3,000,000 b/s.
  private static StreamSession encodedLadder(AudioDecision audio) {
    return StreamSessionFixture.abrSessionBuilder()
        .transcodeDecision(
            StreamSessionFixture.fullTranscodeDecision("h264").withAudioDecision(audio))
        .build();
  }

  private static AudioDecision flacEncode(
      ChannelLayout layout, WrittenSamples samples, long bitrate) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(layout.getChannels())
        .bitrate(bitrate)
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(samples))
        .build();
  }

  /**
   * An unmeasured FLAC encode, its 65 % count, and the 1080p variant's BANDWIDTH and
   * AVERAGE-BANDWIDTH beside it.
   */
  @Builder
  private record UnmeasuredFlacEncode(
      @NonNull ChannelLayout layout,
      @NonNull WrittenSamples samples,
      long bitrate,
      @NonNull String variant) {

    @Override
    public String toString() {
      return layout.getFfmpegName()
          + " at "
          + samples.sampleRateHz()
          + " Hz and "
          + samples.bitDepth()
          + " bits";
    }
  }

  /** A FLAC encode beside the measured copy, and the copy's BANDWIDTH and AVERAGE-BANDWIDTH. */
  @Builder
  private record MeasuredCopy(
      @NonNull String scenario, @NonNull AudioDecision audio, @NonNull String variant) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
