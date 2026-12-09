package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;

/** The subtitle extraction attempt that an HLS stream session of a media file reads. */
@FunctionalInterface
public interface SubtitleRenditionSource {

  /**
   * The media file's subtitle extraction of the probe's source snapshot, with one rendition for
   * each extracted track in track order. No attempt while no such extraction is stored.
   */
  StreamSessionSubtitles subtitlesOf(MediaFile mediaFile, MediaProbe probe);
}
