package com.streamarr.server.compose;

import java.time.Duration;

/** How the server answered one request for a stream URL, as a player sees it. */
sealed interface StreamResponse {

  record Delivered(int bytes) implements StreamResponse {}

  record Answered(int status, int bytes) implements StreamResponse {}

  record ConnectionFailed(String failure) implements StreamResponse {}

  record TimedOut(Duration after) implements StreamResponse {}

  /** A player retries a connection error and an empty HTTP 503 until the server answers. */
  default boolean retried() {
    return switch (this) {
      case ConnectionFailed _ -> true;
      case Answered(var status, var bytes) -> status == 503 && bytes == 0;
      case Delivered _, TimedOut _ -> false;
    };
  }
}
