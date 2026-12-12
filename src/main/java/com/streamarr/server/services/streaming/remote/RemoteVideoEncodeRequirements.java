package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.remote.protocol.RemoteImageSubtitleFormatMapper;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import java.util.Optional;
import java.util.Set;

// An older worker refuses an encode whose output is not 8-bit SDR, and an encoder that passed the
// 8-bit test encode can still fail a 10-bit one. Each such encode therefore goes only to a worker
// whose encoder of the codec family lists every feature the encode needs (#397).
final class RemoteVideoEncodeRequirements {

  private RemoteVideoEncodeRequirements() {}

  static Set<VideoEncodeFeature> features(TranscodeDecision decision) {
    var video = decision.getVideo();
    if (video.getMode() != VideoMode.VIDEO_MODE_ENCODE) {
      return Set.of();
    }

    var burnIn =
        RemoteImageSubtitleFormatMapper.fromProto(decision.getBurnedInSubtitle().getFormat());
    return outputFormat(video).encodeFeaturesFrom(sourceBase(video), burnIn);
  }

  private static EncodeFormat outputFormat(VideoDecision video) {
    return switch (video.getOutputDynamicRange().getCompatibleBase()) {
      case COMPATIBLE_BASE_PQ -> EncodeFormat.hdr(VideoRange.PQ);
      case COMPATIBLE_BASE_HLG -> EncodeFormat.hdr(VideoRange.HLG);
      case COMPATIBLE_BASE_UNSPECIFIED, COMPATIBLE_BASE_NONE, COMPATIBLE_BASE_SDR, UNRECOGNIZED ->
          sdrFormatAt(video.getOutputBitDepth());
    };
  }

  // An omitted SDR depth reads as zero. Legacy jobs need 10-bit support for any depth above eight.
  private static EncodeFormat sdrFormatAt(int outputBitDepth) {
    return outputBitDepth > 8 ? EncodeFormat.SDR_10_BIT : EncodeFormat.SDR_8_BIT;
  }

  private static CompatibleBase sourceBase(VideoDecision video) {
    return switch (video.getSourceDynamicRange().getCompatibleBase()) {
      case COMPATIBLE_BASE_NONE -> CompatibleBase.NONE;
      case COMPATIBLE_BASE_SDR -> CompatibleBase.SDR;
      case COMPATIBLE_BASE_PQ -> CompatibleBase.PQ;
      case COMPATIBLE_BASE_HLG -> CompatibleBase.HLG;
      case COMPATIBLE_BASE_UNSPECIFIED, UNRECOGNIZED -> CompatibleBase.UNSPECIFIED;
    };
  }

  // Empty for a feature that this server does not know yet, which no decision needs.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  static Optional<VideoEncodeFeature> fromProto(
      com.streamarr.transcode.v1.VideoEncodeFeature feature) {
    return switch (feature) {
      case VIDEO_ENCODE_FEATURE_TEN_BIT -> Optional.of(VideoEncodeFeature.TEN_BIT);
      case VIDEO_ENCODE_FEATURE_PQ -> Optional.of(VideoEncodeFeature.PQ);
      case VIDEO_ENCODE_FEATURE_HLG -> Optional.of(VideoEncodeFeature.HLG);
      case VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ ->
          Optional.of(VideoEncodeFeature.DOLBY_VISION_TO_PQ);
      case VIDEO_ENCODE_FEATURE_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
    };
  }
}
