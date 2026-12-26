package com.streamarr.server.exceptions;

/**
 * Another server instance plays the stream that a ServerAdmin ends, and no NATS connection reaches
 * it. The stream plays on. The client may retry the request.
 */
public class ServerInstanceUnreachableException extends RuntimeException {

  public ServerInstanceUnreachableException() {
    super(
        "The stream plays on, because its server can't be reached right now. Try again in a few"
            + " minutes.");
  }
}
