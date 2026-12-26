package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Transcode Request Tests")
class TranscodeRequestTest {

  @Test
  @DisplayName(
      "Should leave the frame rate, the pinned encoder and the encoder preset empty when the"
          + " builder omits them")
  void shouldLeaveFrameRatePinnedEncoderAndEncoderPresetEmptyWhenBuilderOmitsThem() {
    var request = requestBuilder().build();

    assertThat(request.outputFrameRate()).isEmpty();
    assertThat(request.pinnedEncoder()).isEmpty();
    assertThat(request.encoderPreset()).isEmpty();
  }

  @Test
  @DisplayName("Should carry no keyframe seek position when the builder sets none")
  void shouldCarryNoKeyframeSeekPositionWhenTheBuilderSetsNone() {
    var request = requestBuilder().build();

    assertThat(request.keyframeSeekPosition()).isEmpty();
  }

  @Test
  @DisplayName("Should reject a null keyframe seek position when the builder receives one")
  void shouldRejectANullKeyframeSeekPositionWhenTheBuilderReceivesOne() {
    var builder = requestBuilder();

    assertThatThrownBy(() -> builder.keyframeSeekPosition(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("keyframeSeekPosition");
  }

  @Test
  @DisplayName(
      "Should keep the stored keyframe's seek position beside the keyframe read time when an"
          + " encoded attempt carries both")
  void shouldKeepTheStoredKeyframesSeekPositionBesideTheKeyframeReadTimeWhenAnAttemptCarriesBoth() {
    var request =
        requestBuilder()
            .keyframeSeekPosition(Optional.of(Duration.ofSeconds(12)))
            .readFromLastKeyframePresentingAtOrBefore(Optional.of(Duration.ofMillis(17_500)))
            .build();

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofSeconds(12));
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .hasValue(Duration.ofMillis(17_500));
  }

  @Test
  @DisplayName("Should reject construction when the pinned encoder is missing")
  void shouldRejectConstructionWhenThePinnedEncoderIsMissing() {
    var request = requestBuilder().build();

    assertThatThrownBy(() -> withoutPinnedEncoder(request))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("pinnedEncoder");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName("Should plan the encode from the variant's output when the attempt encodes video")
  void shouldPlanTheEncodeFromTheVariantsOutputWhenTheAttemptEncodesVideo(TranscodeMode mode) {
    var request = attemptOf(mode).build();

    assertThat(request.videoEncodeDecision())
        .contains(
            VideoEncodeDecision.of(
                EncodedVideoOutput.builder()
                    .codecFamily("h264")
                    .width(1920)
                    .height(1080)
                    .frameRate(new Fraction(60, 1))
                    .bitrate(5_000_000L)
                    .build()));
    assertThat(request.videoEncodeDecision().map(VideoEncodeDecision::codecString))
        .contains("avc1.64002A");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should plan no encode when the attempt copies the video")
  void shouldPlanNoEncodeWhenTheAttemptCopiesTheVideo(TranscodeMode mode) {
    var request = attemptOf(mode).build();

    assertThat(request.videoEncodeDecision()).isEmpty();
  }

  @Test
  @DisplayName("Should raise the AV1 level when the exact probed rate exceeds its display limit")
  void shouldRaiseTheAv1LevelWhenTheExactProbedRateExceedsItsDisplayLimit() {
    var rate = new Fraction(1_839_478_091, 26_075_816);
    var source =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(rate))
            .build();
    var request =
        requestBuilder()
            .width(7502)
            .height(4042)
            .bitrate(5_000_000L)
            .transcodeDecision(
                TranscodeDecision.builder()
                    .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                    .videoCodecFamily("av1")
                    .audioDecision(AudioDecision.stereoAac())
                    .subtitleDecision(SubtitleDecision.exclude())
                    .videoSource(Optional.of(source))
                    .build())
            .build();

    assertThat(request.videoEncodeDecision().map(VideoEncodeDecision::level)).contains(62);
    assertThat(request.videoEncodeDecision().map(VideoEncodeDecision::codecString))
        .contains("av01.0.18M.08");
  }

  @Test
  @DisplayName("Should refuse to plan the encode when the attempt has no frame rate")
  void shouldRefuseToPlanTheEncodeWhenTheAttemptHasNoFrameRate() {
    var source =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .frameRateRule(VideoPlaybackFactsFixture.refusedRule())
            .build();
    var request =
        attemptOf(TranscodeMode.FULL_TRANSCODE)
            .transcodeDecision(
                TranscodeDecision.builder()
                    .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                    .videoCodecFamily("h264")
                    .audioDecision(AudioDecision.stereoAac())
                    .subtitleDecision(SubtitleDecision.exclude())
                    .videoSource(Optional.of(source))
                    .build())
            .build();

    assertThatThrownBy(request::videoEncodeDecision)
        .isInstanceOf(UnsupportedVideoEncodeException.class)
        .hasMessageContaining("frame rate");
  }

  @Test
  @DisplayName("Should refuse to plan the encode when the source has no playback facts")
  void shouldRefuseToPlanTheEncodeWhenTheSourceHasNoPlaybackFacts() {
    var request = requestBuilder().build();

    assertThatThrownBy(request::videoEncodeDecision)
        .isInstanceOf(UnsupportedVideoEncodeException.class)
        .hasMessageContaining("frame rate");
  }

  private static TranscodeRequest.TranscodeRequestBuilder attemptOf(TranscodeMode mode) {
    return requestBuilder()
        .width(1920)
        .height(1080)
        .bitrate(5_000_000L)
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(mode)
                .videoCodecFamily("h264")
                .audioDecision(AudioDecision.stereoAac())
                .subtitleDecision(SubtitleDecision.exclude())
                .videoSource(
                    Optional.of(
                        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                            .frameRateRule(
                                VideoPlaybackFactsFixture.declaredRateRule(new Fraction(60, 1)))
                            .build()))
                .build());
  }

  // The builder rejects a null pinned encoder before construction, so this calls the
  // canonical constructor.
  private static TranscodeRequest withoutPinnedEncoder(TranscodeRequest request) {
    return new TranscodeRequest(
        request.registration(),
        request.attemptId(),
        request.sourcePath(),
        request.keyframeSeekPosition(),
        request.readFromLastKeyframePresentingAtOrBefore(),
        request.videoEnd(),
        request.audioStreamEnds(),
        request.exactSegmentStarts(),
        request.targetSegmentDuration(),
        request.outputFrameRate(),
        request.transcodeDecision(),
        request.width(),
        request.height(),
        request.bitrate(),
        request.variantLabel(),
        request.startSequenceNumber(),
        request.mediaSegmentCount(),
        request.encoderPreset(),
        null,
        request.advertisedEnd(),
        request.viewerStatusSource(),
        request.preemptionPolicy());
  }

  private static TranscodeRequest.TranscodeRequestBuilder requestBuilder() {
    return TranscodeRequest.builder()
        .registration(reg(UUID.randomUUID()))
        .sourcePath(Path.of("/media/movies/movie.mkv"))
        .variantLabel(StreamSession.defaultVariant())
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                .videoCodecFamily("h264")
                .audioDecision(AudioDecision.stereoAac())
                .subtitleDecision(SubtitleDecision.exclude())
                .build());
  }
}
