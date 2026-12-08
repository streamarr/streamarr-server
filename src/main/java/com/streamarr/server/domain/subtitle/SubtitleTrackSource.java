package com.streamarr.server.domain.subtitle;

import java.net.URI;
import lombok.NonNull;

/** Where a subtitle extraction reads a track: a stream of the media file, or a subtitle file. */
public sealed interface SubtitleTrackSource {

  record InFileStream(int streamIndex) implements SubtitleTrackSource {}

  /** A subtitle file beside the media file, which is a subtitle track of that media file. */
  record SubtitleFile(@NonNull URI uri) implements SubtitleTrackSource {}
}
