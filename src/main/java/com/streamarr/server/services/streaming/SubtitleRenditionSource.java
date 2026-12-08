package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import java.util.List;
import java.util.UUID;

/** The subtitle renditions that an HLS stream session of a media file serves. */
@FunctionalInterface
public interface SubtitleRenditionSource {

  /**
   * One rendition for each extracted track of the media file's subtitle extraction of the probe's
   * source snapshot, in track order. Empty while no such extraction is stored.
   */
  List<SubtitleRendition> renditionsOf(UUID mediaFileId, MediaProbe probe);
}
