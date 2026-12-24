package com.streamarr.server.exceptions;

/**
 * Code was about to take the playback locks in an order that can make two threads wait for each
 * other forever. That is a mistake in the code. It is no {@link IllegalStateException}, because
 * callers go on after one that a shutdown causes.
 */
public class PlaybackLockOrderException extends RuntimeException {

  public PlaybackLockOrderException(String message) {
    super(message);
  }
}
