package com.streamarr.server.services.streaming.remote.subtitle;

import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import java.util.Map;
import java.util.Set;

/**
 * The documents that a subtitle extraction report call delivered, by their track's position, and
 * the positions whose WebVTT document does not open with the WEBVTT signature.
 */
record ReportedDocuments(
    Map<Integer, Set<SubtitleDocumentFormat>> formats, Set<Integer> unsignedWebVtt) {

  Set<SubtitleDocumentFormat> formatsOf(int position) {
    return formats.getOrDefault(position, Set.of());
  }

  boolean isEmpty() {
    return formats.isEmpty();
  }

  boolean lacksWebVttSignature(int position) {
    return unsignedWebVtt.contains(position);
  }
}
