package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ImageSubtitleFormat;

// Maps the image subtitle formats of ADR 0097 between the domain and the worker contract. Domain
// and protobuf contracts intentionally share simple names.
final class RemoteImageSubtitleFormatMapper {

  private RemoteImageSubtitleFormatMapper() {}

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  static com.streamarr.transcode.v1.ImageSubtitleFormat toProto(ImageSubtitleFormat format) {
    return switch (format) {
      case PGS -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
      case VOBSUB -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB;
      case DVB -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB;
    };
  }
}
