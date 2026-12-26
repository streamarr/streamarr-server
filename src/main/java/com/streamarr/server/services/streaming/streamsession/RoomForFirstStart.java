package com.streamarr.server.services.streaming.streamsession;

/** What a new stream session's first start has found on workers that were full (ADR 0089). */
enum RoomForFirstStart {
  /** A worker runs the job attempt, or it failed for another reason, which playback recovers. */
  FOUND,
  /** A full worker may still make room. */
  AWAITED,
  NONE
}
