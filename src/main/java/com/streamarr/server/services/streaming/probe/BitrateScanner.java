package com.streamarr.server.services.streaming.probe;

import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;

@FunctionalInterface
public interface BitrateScanner {

  /**
   * Measures every requested stream's packets in each keyframe interval of one bitrate scan chunk
   * (ADR 0054). Throws ProbeWorkersBusyException when no worker could start the chunk, so it did
   * not start, and ProbeExecutionException when a retry may succeed.
   */
  BitrateScanChunkOutcome scanChunk(BitrateScanChunkRequest request);

  /**
   * The most keyframe intervals, summed over a chunk's measured streams, that the scanner takes
   * back from one chunk. A chunk that asks for more cannot succeed. A scanner that states no limit
   * takes any chunk.
   */
  default int measuredKeyframeIntervalLimit() {
    return Integer.MAX_VALUE;
  }
}
