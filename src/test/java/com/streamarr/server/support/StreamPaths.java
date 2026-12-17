package com.streamarr.server.support;

import java.util.UUID;

/** The paths below which a test requests a stream session's resources from the server. */
public final class StreamPaths {

  /** A URI template whose first variable is the stream session's ID. */
  public static final String STREAM_SESSION = "/api/stream/{sessionId}";

  private StreamPaths() {}

  /** The path of one resource of the stream session, relative to the stream session's path. */
  public static String resourceOf(UUID streamSessionId, String resource) {
    return STREAM_SESSION.replace("{sessionId}", streamSessionId.toString()) + "/" + resource;
  }
}
