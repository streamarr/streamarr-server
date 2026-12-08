package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/**
 * One text subtitle track's WebVTT document as a subtitle extraction stores it, with cue times in
 * media time (ADR 0112). A subtitle rendition cuts it into one WebVTT segment per media segment of
 * its stream session.
 */
public final class WebVttDocument {

  private WebVttDocument() {}

  /**
   * Reads a WebVTT document: the region and style blocks before its first cue, and its cues. A
   * note, and a block without a timing line of two WebVTT timestamps, is left out.
   *
   * @throws NotAWebVttDocumentException when the text does not open with the {@code WEBVTT}
   *     signature
   */
  public static WebVttDocument parse(@NonNull String text) {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  /**
   * The WebVTT segment of one media segment's interval: the {@code WEBVTT} signature, the identity
   * timestamp map, the document's region and style blocks, then every cue that overlaps the
   * interval, in document order. Each cue keeps its identifier, timing line and text unchanged, so
   * a cue that spans a boundary repeats in both segments with its own times.
   */
  public String segment(@NonNull MediaTimeRange interval) {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
