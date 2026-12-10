package com.streamarr.server.domain.subtitle;

import java.net.URI;
import lombok.NonNull;

/**
 * Where a subtitle extraction reads a track: a stream of the media file, a PGS stream of the media
 * file, a subtitle file, or the captions that a video stream of the media file carries.
 */
public sealed interface SubtitleTrackSource {

  record InFileStream(int streamIndex) implements SubtitleTrackSource {}

  /** A PGS stream of the media file, read as its SUP document (streamarr/streamarr-server#506). */
  record InFilePgsStream(int streamIndex) implements SubtitleTrackSource {}

  /** A subtitle file beside the media file, which is a subtitle track of that media file. */
  record SubtitleFile(@NonNull URI uri) implements SubtitleTrackSource {}

  /**
   * The CEA-608 or CEA-708 captions in a video stream's pictures (streamarr/streamarr-server#505).
   */
  record VideoStreamCaptions(int videoStreamIndex) implements SubtitleTrackSource {}
}
