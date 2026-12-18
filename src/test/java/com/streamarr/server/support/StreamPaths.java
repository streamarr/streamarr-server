package com.streamarr.server.support;

import java.util.UUID;

/** The paths below which a test requests a stream session's resources from the server. */
public final class StreamPaths {

  /**
   * A URI template whose first variable is the stream session's ID, followed by placeholder signed
   * decisions, which the server never verifies for a stream session that it holds.
   */
  public static final String STREAM_SESSION = "/api/stream/{sessionId}/signed-decisions";

  private StreamPaths() {}

  /** Returns the server-root path for a session-relative resource. */
  public static String resourceOf(UUID streamSessionId, String resource) {
    return STREAM_SESSION.replace("{sessionId}", streamSessionId.toString()) + "/" + resource;
  }
}
