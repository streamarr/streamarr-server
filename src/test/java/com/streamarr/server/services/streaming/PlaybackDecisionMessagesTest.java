package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.PlaybackDecisionProto;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CapabilityEntryDelivery;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.ChromaticityCoordinates;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Decision Messages Tests")
class PlaybackDecisionMessagesTest {

  @Test
  @DisplayName("Should read back every value of a decision when the decision travels as a message")
  void shouldReadBackEveryValueOfADecisionWhenTheDecisionTravelsAsAMessage() {
    var decision =
        decision()
            .video(
                new PlaybackDecision.TrackDelivery<>(
                    PlaybackDelivery.COPY, dolbyVisionSource(), dolbyVisionSource()))
            .audio(
                Optional.of(
                    new PlaybackDecision.TrackDelivery<>(
                        PlaybackDelivery.ENCODE, surround("eac3"), surround("aac"))))
            .reasons(List.of(DecisionReason.values()))
            .videoCapabilityEntryRefusals(
                List.of(
                    new VideoCapabilityEntryRefusal(
                        CapabilityEntryDelivery.HLS,
                        2,
                        List.of(DecisionReason.DOLBY_VISION_NOT_DECLARED))))
            .build();

    assertThat(travelled(decision)).isEqualTo(decision);
  }

  @Test
  @DisplayName(
      "Should read back a decision without audio, details or Dolby Vision when the decision"
          + " travels as a message")
  void shouldReadBackADecisionWithoutAudioDetailsOrDolbyVisionWhenTheDecisionTravelsAsAMessage() {
    var decision = decision().build();

    assertThat(travelled(decision)).isEqualTo(decision);
  }

  static Stream<DolbyVision> dolbyVisionWithoutDeclaredFacts() {
    return Stream.of(
        new DolbyVision.Unspecified(),
        new DolbyVision.Absent(),
        DolbyVision.Present.builder().observedRpu(Presence.ABSENT).build());
  }

  @ParameterizedTest
  @MethodSource("dolbyVisionWithoutDeclaredFacts")
  @DisplayName(
      "Should read back details without optional facts when the decision travels as a message")
  void shouldReadBackDetailsWithoutOptionalFactsWhenTheDecisionTravelsAsAMessage(
      DolbyVision dolbyVision) {
    var details =
        VideoFormatDetails.builder()
            .codecProfile(Optional.empty())
            .codecLevel(OptionalInt.empty())
            .bitDepth(OptionalInt.empty())
            .chromaSubsampling(Optional.empty())
            .dynamicRange(new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, dolbyVision))
            .masteringDisplay(Optional.empty())
            .contentLightLevel(Optional.empty())
            .bitstreamRewrites(List.of())
            .build();
    var plain = decision().build();
    var source = plain.video().source().toBuilder().details(Optional.of(details)).build();
    var decision =
        plain.toBuilder()
            .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.ENCODE, source, source))
            .build();

    assertThat(travelled(decision)).isEqualTo(decision);
  }

  @Test
  @DisplayName("Should read back every stated fact when a probe states only some of them")
  void shouldReadBackEveryStatedFactWhenAProbeStatesOnlySomeOfThem() {
    var profileFiveWithoutLevel =
        DolbyVision.Present.builder()
            .declared(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(5))
                        .level(OptionalInt.empty())
                        .baseLayerCompatibilityId(OptionalInt.of(0))
                        .build()))
            .observedRpu(Presence.PRESENT)
            .build();
    var details =
        VideoFormatDetails.builder()
            .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
            .codecLevel(OptionalInt.of(153))
            .bitDepth(OptionalInt.of(10))
            .chromaSubsampling(Optional.of(ChromaSubsampling.CHROMA_420))
            .dynamicRange(
                new VideoDynamicRange(
                    CompatibleBase.NONE, Presence.ABSENT, profileFiveWithoutLevel))
            .masteringDisplay(Optional.empty())
            .contentLightLevel(Optional.empty())
            .bitstreamRewrites(List.of())
            .build();
    var source = dolbyVisionSource().toBuilder().details(Optional.of(details)).build();
    var unstatedAudio =
        AudioFormat.builder()
            .codec("eac3")
            .channels(OptionalInt.empty())
            .bitrate(OptionalLong.empty())
            .build();
    var decision =
        decision()
            .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.COPY, source, source))
            .audio(
                Optional.of(
                    new PlaybackDecision.TrackDelivery<>(
                        PlaybackDelivery.ENCODE, unstatedAudio, surround("aac"))))
            .build();

    assertThat(travelled(decision)).isEqualTo(decision);
  }

  @Test
  @DisplayName(
      "Should refuse a message when it names a value that this server instance does not know")
  void shouldRefuseAMessageWhenItNamesAValueThatThisServerInstanceDoesNotKnow() {
    var message = PlaybackDecisionMessages.toMessage(decision().build()).toBuilder();
    message.getVideoBuilder().setDeliveryValue(99);
    var unknown = message.build();

    assertThatThrownBy(() -> PlaybackDecisionMessages.fromMessage(unknown))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "Should refuse a message when its video details name a value that this server instance does"
          + " not know")
  void shouldRefuseAMessageWhenItsVideoDetailsNameAValueThatThisServerInstanceDoesNotKnow() {
    var unknownCodecProfile = withSourceDetails(details -> details.setCodecProfileValue(99));
    var unknownChromaSubsampling =
        withSourceDetails(details -> details.setChromaSubsamplingValue(99));

    assertThatThrownBy(() -> PlaybackDecisionMessages.fromMessage(unknownCodecProfile))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PlaybackDecisionMessages.fromMessage(unknownChromaSubsampling))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static PlaybackDecisionProto.PlaybackDecision withSourceDetails(
      Consumer<PlaybackDecisionProto.VideoFormatDetails.Builder> change) {
    var source = dolbyVisionSource();
    var decision =
        decision()
            .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.COPY, source, source))
            .build();
    var message = PlaybackDecisionMessages.toMessage(decision).toBuilder();
    change.accept(message.getVideoBuilder().getSourceBuilder().getDetailsBuilder());
    return message.build();
  }

  private static PlaybackDecision travelled(PlaybackDecision decision) {
    try {
      return PlaybackDecisionMessages.fromMessage(
          PlaybackDecisionProto.PlaybackDecision.parseFrom(
              PlaybackDecisionMessages.toMessage(decision).toByteArray()));
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A written decision did not parse", e);
    }
  }

  private static PlaybackDecision.PlaybackDecisionBuilder decision() {
    var video =
        VideoFormat.builder()
            .codec("h264")
            .width(1920)
            .height(1080)
            .frameRate(OptionalDouble.empty())
            .bitrate(OptionalLong.empty())
            .videoRange(VideoRange.SDR)
            .dolbyVision(false)
            .build();
    return PlaybackDecision.builder()
        .formatAttempt(1)
        .streamSessionId(UUID.randomUUID())
        .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.DIRECT_PLAY, video, video))
        .audio(Optional.empty())
        .reasons(List.of())
        .videoCapabilityEntryRefusals(List.of());
  }

  private static VideoFormat dolbyVisionSource() {
    var dolbyVision =
        DolbyVision.Present.builder()
            .declared(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(8))
                        .level(OptionalInt.of(6))
                        .baseLayerCompatibilityId(OptionalInt.of(1))
                        .build()))
            .observedRpu(Presence.PRESENT)
            .enhancementLayer(DolbyVisionEnhancementLayer.MEL)
            .build();
    return VideoFormat.builder()
        .codec("hevc")
        .width(3840)
        .height(2160)
        .frameRate(OptionalDouble.of(23.976))
        .bitrate(OptionalLong.of(40_000_000L))
        .videoRange(VideoRange.PQ)
        .dolbyVision(true)
        .details(
            Optional.of(
                VideoFormatDetails.builder()
                    .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
                    .codecLevel(OptionalInt.of(153))
                    .bitDepth(OptionalInt.of(10))
                    .chromaSubsampling(Optional.of(ChromaSubsampling.CHROMA_420))
                    .dynamicRange(
                        new VideoDynamicRange(CompatibleBase.PQ, Presence.PRESENT, dolbyVision))
                    .masteringDisplay(
                        Optional.of(
                            MasteringDisplayColorVolume.builder()
                                .red(new ChromaticityCoordinates(34_000, 16_000))
                                .green(new ChromaticityCoordinates(13_250, 34_500))
                                .blue(new ChromaticityCoordinates(7_500, 3_000))
                                .whitePoint(new ChromaticityCoordinates(15_635, 16_450))
                                .maxLuminance(10_000_000L)
                                .minLuminance(50L)
                                .build()))
                    .contentLightLevel(Optional.of(new ContentLightLevel(1_000, 400)))
                    .bitstreamRewrites(List.of(BitstreamRewrite.values()))
                    .build()))
        .build();
  }

  private static AudioFormat surround(String codec) {
    return AudioFormat.builder()
        .codec(codec)
        .channels(OptionalInt.of(6))
        .bitrate(OptionalLong.of(640_000L))
        .build();
  }
}
