package com.streamarr.server.services.streaming.remote.protocol;

import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import java.util.Optional;

// Maps the image subtitle formats of ADR 0097 between the domain and the worker contract. Domain
// and protobuf contracts intentionally share simple names.
public final class RemoteImageSubtitleFormatMapper {

  private RemoteImageSubtitleFormatMapper() {}

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static com.streamarr.transcode.v1.ImageSubtitleFormat toProto(ImageSubtitleFormat format) {
    return switch (format) {
      case PGS -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
      case VOBSUB -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB;
      case DVB -> com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB;
    };
  }

  /** The domain format of a contract value, or empty for one that the domain does not name. */
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static Optional<ImageSubtitleFormat> fromProto(
      com.streamarr.transcode.v1.ImageSubtitleFormat format) {
    return switch (format) {
      case IMAGE_SUBTITLE_FORMAT_PGS -> Optional.of(ImageSubtitleFormat.PGS);
      case IMAGE_SUBTITLE_FORMAT_VOBSUB -> Optional.of(ImageSubtitleFormat.VOBSUB);
      case IMAGE_SUBTITLE_FORMAT_DVB -> Optional.of(ImageSubtitleFormat.DVB);
      case IMAGE_SUBTITLE_FORMAT_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
    };
  }
}
