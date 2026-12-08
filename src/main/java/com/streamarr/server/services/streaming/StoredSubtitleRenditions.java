package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Names each extracted text track of a stored subtitle extraction as a rendition of its subtitle
 * group (ADR 0114). A failed track has no rendition; a damaged track and a track without cues do.
 */
@Service
@RequiredArgsConstructor
public class StoredSubtitleRenditions implements SubtitleRenditionSource {

  private final SubtitleExtractionReader extractions;

  @Override
  public List<SubtitleRendition> renditionsOf(UUID mediaFileId, MediaProbe probe) {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
