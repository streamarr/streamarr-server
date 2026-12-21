package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.CompatibleBase.HLG;
import static com.streamarr.server.domain.streaming.CompatibleBase.NONE;
import static com.streamarr.server.domain.streaming.CompatibleBase.PQ;
import static com.streamarr.server.domain.streaming.CompatibleBase.SDR;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_HLG;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_PQ;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_SDR;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_HLG;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT;

import com.streamarr.server.services.streaming.streamsession.PlannedEncodeSession;
import com.streamarr.transcode.v1.CompatibleBase;
import com.streamarr.transcode.v1.VideoEncodeFeature;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;

record Av1EncodeCase(Picture source, Picture output, List<VideoEncodeFeature> features) {
  static final Av1EncodeCase SDR_8_BIT = new Av1EncodeCase(Picture.SDR_8, Picture.SDR_8, List.of());
  static final Av1EncodeCase DOLBY_VISION_TO_PQ =
      new Av1EncodeCase(
          Picture.DOLBY_VISION_PROFILE_5,
          Picture.PQ_10,
          List.of(VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ, VIDEO_ENCODE_FEATURE_PQ));

  static Stream<Av1EncodeCase> encodes() {
    return Stream.of(
        SDR_8_BIT,
        new Av1EncodeCase(Picture.SDR_10, Picture.SDR_10, List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
        new Av1EncodeCase(Picture.HLG_10, Picture.HLG_10, List.of(VIDEO_ENCODE_FEATURE_HLG)),
        new Av1EncodeCase(Picture.PQ_10, Picture.PQ_10, List.of(VIDEO_ENCODE_FEATURE_PQ)),
        DOLBY_VISION_TO_PQ);
  }

  Av1EncodeCase as8BitSdr() {
    return new Av1EncodeCase(source, Picture.SDR_8, List.of());
  }

  @RequiredArgsConstructor
  enum Picture {
    SDR_8(SDR, COMPATIBLE_BASE_SDR, 8),
    SDR_10(SDR, COMPATIBLE_BASE_SDR, 10),
    HLG_10(HLG, COMPATIBLE_BASE_HLG, 10),
    PQ_10(PQ, COMPATIBLE_BASE_PQ, 10),
    DOLBY_VISION_PROFILE_5(NONE, CompatibleBase.COMPATIBLE_BASE_NONE, 10);

    @SuppressWarnings("checkstyle:fullyQualifiedName")
    final com.streamarr.server.domain.streaming.CompatibleBase base;

    final CompatibleBase wireBase;
    final int bitDepth;

    PlannedEncodeSession session() {
      return new PlannedEncodeSession(base, bitDepth);
    }
  }
}
