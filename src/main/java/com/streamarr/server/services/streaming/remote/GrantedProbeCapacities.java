package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.transcode.v1.BackgroundProbeCapacityControl;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * The probe capacities that one worker session grants. No probe holds a particular unit: the
 * background units in use are the background probes plus the playback probes beyond the playback
 * probe capacity, the formula that the worker also uses.
 */
final class GrantedProbeCapacities {
  private final int playbackProbeCapacity;
  private final BackgroundProbeCapacityControl backgroundProbeCapacityControl;
  private final ProbeAttempts.Session probes;

  // Guard both changing grants together, and each fit check with its reservation. Probe dispatch
  // and capacity reads and changes take only this monitor, so they never wait for a job attempt's
  // start, publication or stop.
  private int backgroundProbeCapacity;
  private int keyframePacketScanCapacity;

  GrantedProbeCapacities(
      @NonNull WorkerRegistration registration, @NonNull ProbeAttempts.Session probes) {
    playbackProbeCapacity = registration.getPlaybackProbeCapacity();
    backgroundProbeCapacityControl = registration.getBackgroundProbeCapacityControl();
    backgroundProbeCapacity = registration.getBackgroundProbeCapacity();
    keyframePacketScanCapacity = registration.getKeyframePacketScanCapacity();
    this.probes = probes;
  }

  BackgroundProbeCapacityControl backgroundProbeCapacityControl() {
    return backgroundProbeCapacityControl;
  }

  /** Runs the operation while this session's probe reservations and capacity changes wait. */
  synchronized <T> T withReservationsWaiting(@NonNull Supplier<T> operation) {
    return operation.get();
  }

  synchronized void update(@NonNull ProbeCapacityChanged changed) {
    backgroundProbeCapacity = changed.getBackgroundProbeCapacity();
    keyframePacketScanCapacity = changed.getKeyframePacketScanCapacity();
  }

  /**
   * Reserves a unit of the probe's kind for the attempt. Answers why not when no unit of the kind
   * is free or the attempt already runs, and is empty when the attempt holds its unit.
   */
  synchronized Optional<ProbeRefusal> tryReserve(UUID attemptId, PendingProbe pending) {
    if (!fits(ProbeKind.of(pending.request()), probes.runningKinds())) {
      return Optional.of(ProbeRefusal.WORKERS_BUSY);
    }

    if (!probes.reserve(attemptId, pending)) {
      return Optional.of(ProbeRefusal.ATTEMPT_IN_PROGRESS);
    }

    return Optional.empty();
  }

  private boolean fits(ProbeKind kind, Collection<ProbeKind> running) {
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
  boolean hasFreePlaybackUnit() {
    return InUse.of(probes.runningKinds()).playback() < playbackProbeCapacity;
  }

  synchronized ProbeCapacity capacity() {
    var inUse = InUse.of(probes.runningKinds());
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
