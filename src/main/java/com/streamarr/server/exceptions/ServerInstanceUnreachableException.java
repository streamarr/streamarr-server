package com.streamarr.server.exceptions;

/**
 * Another server instance may play the stream that a ServerAdmin ends, and no NATS connection
 * reaches it. The client may retry the request.
 */
public class ServerInstanceUnreachableException extends RuntimeException {

  public ServerInstanceUnreachableException() {
    super(
        "This stream may still be playing on another server that can't be reached right now. Try"
            + " again in a few minutes.");
  }
}
