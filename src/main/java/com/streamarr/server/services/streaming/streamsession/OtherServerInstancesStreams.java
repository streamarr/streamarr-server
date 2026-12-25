package com.streamarr.server.services.streaming.streamsession;

import java.util.Map;
import java.util.UUID;

/** What the active streams of the other server instances count against the upload budget. */
public interface OtherServerInstancesStreams {

  /**
   * The counted bitrate of each playback session in a current snapshot (ADR 0120), without the ones
   * that count nothing. One that several snapshots carry counts once, at the highest bitrate.
   */
  Map<UUID, Long> countedBitrates();
}
