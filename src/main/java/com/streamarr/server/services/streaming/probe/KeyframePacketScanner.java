package com.streamarr.server.services.streaming.probe;

import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;

@FunctionalInterface
public interface KeyframePacketScanner {

  /**
   * Probes the source like {@link FfprobeService#probe}, but scans every packet of the chosen video
   * stream for keyframes instead of reading the container index.
   *
   * @throws com.streamarr.server.exceptions.ProbeWorkersBusyException when no worker can start it
   */
  ProbeOutcome scanKeyframePackets(ProbeExecutionRequest request);
}
