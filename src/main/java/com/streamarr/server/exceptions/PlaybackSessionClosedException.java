package com.streamarr.server.exceptions;

public class PlaybackSessionClosedException extends RuntimeException {
  private static final String MESSAGE = "The playback session is closed.";

  public PlaybackSessionClosedException() {
    super(MESSAGE);
  }

  public PlaybackSessionClosedException(Throwable cause) {
    super(MESSAGE, cause);
  }
}
