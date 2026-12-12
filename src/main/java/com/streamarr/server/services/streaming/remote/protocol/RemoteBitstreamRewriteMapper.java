package com.streamarr.server.services.streaming.remote.protocol;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import java.util.Optional;

// Maps the bitstream rewrites of ADR 0036 between the domain and the worker contract. Domain and
// protobuf contracts intentionally share simple names.
public final class RemoteBitstreamRewriteMapper {

  private RemoteBitstreamRewriteMapper() {}

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static com.streamarr.transcode.v1.BitstreamRewrite toProto(BitstreamRewrite rewrite) {
    return switch (rewrite) {
      case NAME_ASSUMED_SOURCE_MATRIX ->
          com.streamarr.transcode.v1.BitstreamRewrite.BITSTREAM_REWRITE_NAME_ASSUMED_SOURCE_MATRIX;
      case STRIP_DOLBY_VISION ->
          com.streamarr.transcode.v1.BitstreamRewrite.BITSTREAM_REWRITE_STRIP_DOLBY_VISION;
      case STRIP_HDR10_PLUS ->
          com.streamarr.transcode.v1.BitstreamRewrite.BITSTREAM_REWRITE_STRIP_HDR10_PLUS;
      case NORMALIZE_DOLBY_VISION_RECORD ->
          com.streamarr.transcode.v1.BitstreamRewrite
              .BITSTREAM_REWRITE_NORMALIZE_DOLBY_VISION_RECORD;
      case CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1 ->
          com.streamarr.transcode.v1.BitstreamRewrite
              .BITSTREAM_REWRITE_CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1;
    };
  }

  /** The domain rewrite of a contract value, or empty for one that the domain does not name. */
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static Optional<BitstreamRewrite> fromProto(int value) {
    return switch (com.streamarr.transcode.v1.BitstreamRewrite.forNumber(value)) {
      case BITSTREAM_REWRITE_STRIP_DOLBY_VISION -> Optional.of(BitstreamRewrite.STRIP_DOLBY_VISION);
      case BITSTREAM_REWRITE_STRIP_HDR10_PLUS -> Optional.of(BitstreamRewrite.STRIP_HDR10_PLUS);
      case BITSTREAM_REWRITE_NORMALIZE_DOLBY_VISION_RECORD ->
          Optional.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
      case BITSTREAM_REWRITE_CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1 ->
          Optional.of(BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1);
      case BITSTREAM_REWRITE_NAME_ASSUMED_SOURCE_MATRIX ->
          Optional.of(BitstreamRewrite.NAME_ASSUMED_SOURCE_MATRIX);
      case BITSTREAM_REWRITE_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
      case null -> Optional.empty();
    };
  }
}
