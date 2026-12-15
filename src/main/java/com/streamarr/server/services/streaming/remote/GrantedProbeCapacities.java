package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.transcode.v1.BackgroundProbeCapacityControl;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import java.util.Collection;
import lombok.NonNull;

/**
 * The probe capacities that one worker session grants. No probe holds a particular unit: the
 * background units in use are the background probes plus the playback probes beyond the playback
 * probe capacity, the formula that the worker also uses.
 */
final class GrantedProbeCapacities {
  private final int playbackProbeCapacity;
  private final BackgroundProbeCapacityControl backgroundProbeCapacityControl;

  // Guard both changing grants together. Meter reads take only this monitor, so they never
  // wait for a segment publication holding the registration monitor.
  private int backgroundProbeCapacity;
  private int keyframePacketScanCapacity;

  GrantedProbeCapacities(@NonNull WorkerRegistration registration) {
    playbackProbeCapacity = registration.getPlaybackProbeCapacity();
    backgroundProbeCapacityControl = registration.getBackgroundProbeCapacityControl();
    backgroundProbeCapacity = registration.getBackgroundProbeCapacity();
    keyframePacketScanCapacity = registration.getKeyframePacketScanCapacity();
  }

  BackgroundProbeCapacityControl backgroundProbeCapacityControl() {
    return backgroundProbeCapacityControl;
  }

  synchronized void update(@NonNull ProbeCapacityChanged changed) {
    backgroundProbeCapacity = changed.getBackgroundProbeCapacity();
    keyframePacketScanCapacity = changed.getKeyframePacketScanCapacity();
  }

  synchronized boolean fits(ProbeKind kind, Collection<ProbeKind> running) {
    var inUse = InUse.of(running);
    return switch (kind) {
      case PLAYBACK -> inUse.playback() < playbackProbeCapacity || freeBackgroundUnits(inUse) > 0;
      case BACKGROUND -> freeBackgroundUnits(inUse) > 0;
      case KEYFRAME_PACKET_SCAN -> inUse.keyframePacketScans() < keyframePacketScanCapacity;
    };
  }

  synchronized int units(ProbeKind kind) {
    return switch (kind) {
      case PLAYBACK -> playbackProbeCapacity;
      case BACKGROUND -> backgroundProbeCapacity;
      case KEYFRAME_PACKET_SCAN -> keyframePacketScanCapacity;
    };
  }

  /** Whether the worker has a unit that only a playback probe may take free. */
  boolean hasFreePlaybackUnit(Collection<ProbeKind> running) {
    return InUse.of(running).playback() < playbackProbeCapacity;
  }

  synchronized ProbeCapacity capacity(Collection<ProbeKind> running) {
    var inUse = InUse.of(running);
    return ProbeCapacity.builder()
        .playbackProbeCapacity(playbackProbeCapacity)
        .backgroundProbeCapacity(backgroundProbeCapacity)
        .keyframePacketScanCapacity(keyframePacketScanCapacity)
        .freePlaybackProbeUnits(Math.max(0, playbackProbeCapacity - inUse.playback()))
        .freeBackgroundProbeUnits(freeBackgroundUnits(inUse))
        .freeKeyframePacketScanUnits(
            Math.max(0, keyframePacketScanCapacity - inUse.keyframePacketScans()))
        .runningProbes(inUse.playback() + inUse.background())
        .runningPlaybackProbes(inUse.playback())
        .runningKeyframePacketScans(inUse.keyframePacketScans())
        .build();
  }

  private int freeBackgroundUnits(InUse inUse) {
    var used = inUse.background() + Math.max(0, inUse.playback() - playbackProbeCapacity);
    return Math.max(0, backgroundProbeCapacity - used);
  }

  private record InUse(int playback, int background, int keyframePacketScans) {

    private static InUse of(Collection<ProbeKind> running) {
      return new InUse(
          ProbeKind.PLAYBACK.countIn(running),
          ProbeKind.BACKGROUND.countIn(running),
          ProbeKind.KEYFRAME_PACKET_SCAN.countIn(running));
    }
  }
}
