package com.streamarr.server.services.streaming.remote.subtitle;

import com.google.protobuf.ByteString;

/**
 * The first bytes of a WebVTT document as its chunks arrive, enough to read the WEBVTT signature:
 * an optional byte order mark, then WEBVTT, then a space, a tab, a line end or the document's end.
 */
final class WebVttHead {

  private static final ByteString BYTE_ORDER_MARK = ByteString.copyFromUtf8("\uFEFF");
  private static final ByteString SIGNATURE = ByteString.copyFromUtf8("WEBVTT");
  private static final int LENGTH_BYTES = BYTE_ORDER_MARK.size() + SIGNATURE.size() + 1;

  private final int trackPosition;
  private ByteString bytes = ByteString.EMPTY;

  WebVttHead(int trackPosition) {
    this.trackPosition = trackPosition;
  }

  int trackPosition() {
    return trackPosition;
  }

  void read(ByteString chunk) {
    var missingBytes = LENGTH_BYTES - bytes.size();
    if (missingBytes <= 0) {
      return;
    }

    bytes = bytes.concat(chunk.substring(0, Math.min(missingBytes, chunk.size())));
  }

  // Asked once the document's last byte has arrived, since a document may end right after WEBVTT.
  boolean opensWithTheSignature() {
    var text = bytes.startsWith(BYTE_ORDER_MARK) ? bytes.substring(BYTE_ORDER_MARK.size()) : bytes;
    if (!text.startsWith(SIGNATURE)) {
      return false;
    }

    return text.size() == SIGNATURE.size() || endsTheSignature(text.byteAt(SIGNATURE.size()));
  }

  private static boolean endsTheSignature(byte next) {
    return next == ' ' || next == '\t' || next == '\n' || next == '\r';
  }
}
