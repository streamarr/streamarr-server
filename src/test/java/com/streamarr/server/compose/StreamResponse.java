package com.streamarr.server.compose;

import java.time.Duration;

/** How the server answered one request for a stream URL, as a player sees it. */
sealed interface StreamResponse {

  record Delivered(int bytes) implements StreamResponse {}

  record Answered(int status, int bytes) implements StreamResponse {}

  record ConnectionFailed(String failure) implements StreamResponse {}

  record TimedOut(Duration after) implements StreamResponse {}

  /** Caddy stays up during a restart. Retry its empty 502 and the server's empty 503. */
  default boolean retried() {
    return switch (this) {
      case Answered(var status, var bytes) -> (status == 502 || status == 503) && bytes == 0;
      case ConnectionFailed _, Delivered _, TimedOut _ -> false;
    };
  }
}
