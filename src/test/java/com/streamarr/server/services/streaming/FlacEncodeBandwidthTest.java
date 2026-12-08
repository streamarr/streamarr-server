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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * What a FLAC encode of the session's audio counts in the multivariant playlist (ADR 0054). A FLAC
 * encode has no target bitrate, so without a measurement it counts 65 % of its PCM bitrate plus its
 * framing in AVERAGE-BANDWIDTH. Its peak is the full PCM bitrate over a segment's frames widened by
 * one frame, plus that segment's framing. An encoded variant, or a copy without a measured peak,
 * then advertises BANDWIDTH as 1.2 × AVERAGE-BANDWIDTH without the audio, plus that peak.
 *
 * <p>Segments last the 6 s target. A 48 kHz FLAC encode writes frames of 2,400 samples, 50 ms, so a
 * segment holds 120 frames, and 121 at its peak. Each segment carries 64 bytes of track framing and
 * each frame 16 bytes. The stereo 16-bit encode is 1,536,000 b/s of PCM, which counts 998,400 b/s,
 * and its framing (64 + 120 × 16) × 8 / 6 = 2,645.3 b/s, so 1,001,046 b/s on average. Its peak is
 * (1,536,000 × 6.05 + (64 + 121 × 16) × 8) / 6 = 1,551,466.7 b/s.
 */
@Tag("UnitTest")
@DisplayName("FLAC Encode Bandwidth Tests")
class FlacEncodeBandwidthTest {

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
        .contains("BANDWIDTH=7551467,AVERAGE-BANDWIDTH=6001046,")
        .contains("BANDWIDTH=5151467,AVERAGE-BANDWIDTH=4001046,");
  }

  // 48 kHz × 24 bits × 6 channels is 6,912,000 b/s of PCM, which counts 4,492,800 b/s. It averages
  // 4,495,446 b/s with its framing and peaks at (6,912,000 × 6.05 + 16,000) / 6 = 6,972,266.7 b/s.
  @Test
  @DisplayName(
      "Should count a 24-bit 5.1 FLAC encode's own PCM bitrate when the session encodes more"
          + " channels at a greater depth")
  void
      shouldCountA24Bit51FlacEncodesOwnPcmBitrateWhenTheSessionEncodesMoreChannelsAtAGreaterDepth() {
    var surround =
        flacEncode(ChannelLayout.FIVE_POINT_ONE_SIDE, new WrittenSamples(48_000, 24), 4_492_800L);

    var playlist = multivariantPlaylist(encodedLadder(surround));

    assertThat(playlist).contains("BANDWIDTH=12972267,AVERAGE-BANDWIDTH=9495446,");
  }

  // 44.1 kHz frames hold 2,205 samples, so 6 s still hold 120 frames. 1,411,200 b/s of PCM counts
  // 917,280 b/s, plus the same framing, and peaks at (1,411,200 × 6.05 + 16,000) / 6 =
  // 1,425,626.7 b/s.
  @Test
  @DisplayName("Should count a FLAC encode at the source's rate when the source runs at 44.1 kHz")
  void shouldCountAFlacEncodeAtTheSourcesRateWhenTheSourceRunsAt441Khz() {
    var audio = flacEncode(ChannelLayout.STEREO, new WrittenSamples(44_100, 16), 917_280L);

    var playlist = multivariantPlaylist(encodedLadder(audio));

    assertThat(playlist).contains("BANDWIDTH=7425627,AVERAGE-BANDWIDTH=5919926,");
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

    assertThat(playlist).contains("BANDWIDTH=7551467,AVERAGE-BANDWIDTH=6001046,");
  }

  // A measured copy advertises its own peak. Its 6 s segment 2 holds 902,400 video bytes, 1,203,200
  // b/s, and each segment the FLAC encode's 121 frames at the PCM bitrate with their framing,
  // 1,551,466.7 b/s. On average, the copy delivers 2,414,400 video bytes and the FLAC encode's 720
  // frames of framing and 384 bytes of track framing over 36 s, 539,178.7 b/s, plus 998,400 b/s.
  @Test
  @DisplayName(
      "Should add the FLAC encode's PCM bitrate to each segment of a measured copy when the copy"
          + " has a measured peak")
  void shouldAddTheFlacEncodesPcmBitrateToEachSegmentOfAMeasuredCopyWhenTheCopyHasAMeasuredPeak() {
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
                    .audioDecision(STEREO_16_BIT_FLAC)
                    .build())
            .build();

    var playlist = multivariantPlaylist(session);

    assertThat(playlist).contains("BANDWIDTH=2754667,AVERAGE-BANDWIDTH=1537579,");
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
}
