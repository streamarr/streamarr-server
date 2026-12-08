package com.streamarr.server.domain.streaming;

/** A text that does not open with the {@code WEBVTT} signature, so it is no WebVTT document. */
public class NotAWebVttDocumentException extends RuntimeException {

  public NotAWebVttDocumentException(String message) {
    super(message);
  }
}
