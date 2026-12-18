package com.streamarr.server.exceptions;

/**
 * The process cannot start a missing stream session yet, such as before a worker session opens. The
 * server answers an empty {@code 503}, and the player retries (ADR 0019).
 */
public class StreamSessionStartsLaterException extends RuntimeException {

  public StreamSessionStartsLaterException() {
    super("The stream session cannot start yet.");
  }

  public StreamSessionStartsLaterException(Throwable cause) {
    super("The stream session cannot start yet.", cause);
  }
}
