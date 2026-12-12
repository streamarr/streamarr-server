package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.VideoEncodeFeature.BURN_IN_PGS;
import static com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.hardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264NotKeyframeVerified;
import static com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Worker Encoders Tests")
class WorkerEncodersTest {

  private static final WorkerVerifiedVideoEncoder HARDWARE =
      keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc");
  private static final WorkerVerifiedVideoEncoder SOFTWARE =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264").toBuilder()
          .setKeyframeVerified(true)
          .build();

  @Test
  @DisplayName("Should share only burn-in features when hardware and software offers differ")
  void shouldShareOnlyBurnInFeaturesWhenHardwareAndSoftwareOffersDiffer() {
    var encoders =
        new WorkerEncoders(
            WorkerCapabilities.newBuilder()
                .addVideoEncoders(
                    HARDWARE.toBuilder().addEncodeFeatures(VIDEO_ENCODE_FEATURE_TEN_BIT))
                .addVideoEncoders(hardwareEncoder(VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc"))
                .addSoftwareVideoEncoders(SOFTWARE)
                .addBurnInSubtitleFormats(IMAGE_SUBTITLE_FORMAT_PGS)
                .build());
    var advertised = new ArrayList<WorkerVerifiedEncoder>();
    var software = new ArrayList<WorkerVerifiedEncoder>();

    encoders.addToInventory(advertised, software);

    assertThat(advertised)
        .singleElement()
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .isEqualTo(Set.of(TEN_BIT, BURN_IN_PGS));
    assertThat(software).containsExactly(libx264().withWorkerFeatures(Set.of(BURN_IN_PGS)));
    var tenBit = encode().toBuilder();
    tenBit.getVideoBuilder().setOutputBitDepth(10);
    assertThat(encoders.choose(tenBit.build(), Optional.empty())).contains(advertised.getFirst());
    assertThat(encoders.choose(tenBit.build(), Optional.of(libx264()))).isEmpty();
    tenBit.getVideoBuilder().setSoftwareEncoder(true);
    assertThat(encoders.choose(tenBit.build(), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should preserve registration features and prior family snapshots when offers change")
  void shouldPreserveRegistrationFeaturesAndPriorFamilySnapshotsWhenOffersChange() {
    var encoders =
        new WorkerEncoders(
            WorkerCapabilities.newBuilder()
                .addVideoEncoders(HARDWARE)
                .addBurnInSubtitleFormats(IMAGE_SUBTITLE_FORMAT_PGS)
                .build());
    var families = encoders.verifiedCodecFamilies();

    encoders.replaceCounted(List.of());

    assertThat(families).containsExactly("h264");
    assertThatThrownBy(families::clear).isInstanceOf(UnsupportedOperationException.class);
    assertThat(encoders.verifiedCodecFamilies()).isEmpty();
    encoders.replaceCounted(List.of(SOFTWARE));
    assertThat(encoders.choose(encode(), Optional.empty()))
        .contains(libx264().withWorkerFeatures(Set.of(BURN_IN_PGS)));
    assertThat(encoders.choose(softwareEncode(), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName("Should keep a software pin and reset failure preference when hardware returns")
  void shouldKeepASoftwarePinAndResetFailurePreferenceWhenHardwareReturns() {
    var encoders =
        new WorkerEncoders(
            WorkerCapabilities.newBuilder()
                .addVideoEncoders(HARDWARE)
                .addSoftwareVideoEncoders(SOFTWARE)
                .build());
    var hardware = encoders.choose(encode(), Optional.empty()).orElseThrow();
    assertThat(encoders.comesFirstFor(encode())).isTrue();
    assertThat(encoders.comesFirstFor(softwareEncode())).isFalse();
    assertThat(encoders.isSoftwareEncoderInPlaceOf(libx264().backend(), hardware.backend()))
        .isTrue();

    encoders.recordHardwareFailure(VIDEO_CODEC_FAMILY_H264);
    encoders.replaceCounted(List.of(SOFTWARE));

    assertThat(encoders.comesFirstFor(encode())).isFalse();
    assertThat(encoders.comesFirstFor(softwareEncode())).isTrue();
    var pin = encoders.choose(encode(), Optional.empty());

    encoders.replaceCounted(List.of(HARDWARE));

    assertThat(encoders.comesFirstFor(softwareEncode())).isFalse();
    assertThat(encoders.choose(encode(), Optional.empty())).contains(hardware);
    assertThat(encoders.matchesPin(pin)).isTrue();
    assertThat(encoders.choose(encode(), pin)).contains(libx264());
    assertThat(encoders.choose(softwareEncode(), Optional.empty())).contains(libx264());
  }

  @Test
  @DisplayName("Should reject a pin when the backend matches but keyframe verification differs")
  void shouldRejectAPinWhenTheBackendMatchesButKeyframeVerificationDiffers() {
    var encoders =
        new WorkerEncoders(WorkerCapabilities.newBuilder().addVideoEncoders(SOFTWARE).build());
    var pin = Optional.of(libx264NotKeyframeVerified());

    assertThat(encoders.matchesPin(pin)).isFalse();
    assertThat(encoders.choose(encode(), pin)).isEmpty();
  }

  @Test
  @DisplayName("Should withdraw only the exact offer when the same backend acquires extra features")
  void shouldWithdrawOnlyTheExactOfferWhenTheSameBackendAcquiresExtraFeatures() {
    var encoders =
        new WorkerEncoders(WorkerCapabilities.newBuilder().addVideoEncoders(SOFTWARE).build());
    var original = encoders.choose(encode(), Optional.empty()).orElseThrow();
    var replacement = SOFTWARE.toBuilder().addEncodeFeatures(VIDEO_ENCODE_FEATURE_TEN_BIT).build();

    encoders.replaceCounted(List.of(replacement));

    assertThat(encoders.choose(encode(), Optional.of(original))).contains(original);
    assertThat(encoders.withdraw(original)).isFalse();
    assertThat(encoders.withdraw(original.withWorkerFeatures(Set.of(TEN_BIT)))).isTrue();
    assertThat(encoders.choose(encode(), Optional.empty())).isEmpty();
  }

  private static TranscodeDecision encode() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .setVideo(
            VideoDecision.newBuilder()
                .setMode(VideoMode.VIDEO_MODE_ENCODE)
                .setCodecFamily(VIDEO_CODEC_FAMILY_H264))
        .build();
  }

  private static TranscodeDecision softwareEncode() {
    var decision = encode().toBuilder();
    decision.getVideoBuilder().setSoftwareEncoder(true);
    return decision.build();
  }
}
