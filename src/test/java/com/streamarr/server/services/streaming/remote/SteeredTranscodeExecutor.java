package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** The remote executor, with what a test lets happen between two questions of one recovery pass. */
final class SteeredTranscodeExecutor extends ForwardingTranscodeExecutor {

  private final AtomicReference<Countdown> looksForAStopToMakeRoom = new AtomicReference<>();

  private final AtomicReference<Runnable> afterTheNextLookForWorkers = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeTheNextLookForEncoders = new AtomicReference<>();
  private final AtomicReference<Runnable> afterTheNextChoiceOfAnEncoder = new AtomicReference<>();

  private final AtomicReference<Runnable> afterTheNextVariantStop = new AtomicReference<>();

  private final AtomicReference<Runnable> afterTheNextLookFindsNoRefusal = new AtomicReference<>();

  SteeredTranscodeExecutor(RemoteTranscodeExecutor delegate) {
    super(delegate);
  }

  private record Countdown(int left, Runnable callback) {

    private Countdown next() {
      return left == 0 ? this : new Countdown(left - 1, callback);
    }
  }

  /** Runs once, right after the answer to that many more looks for a stop that made room. */
  void afterLookingForAStopToMakeRoom(int times, Runnable callback) {
    looksForAStopToMakeRoom.set(new Countdown(times, callback));
  }

  /** Runs once, right after the next answer to which workers can run a variant. */
  void afterTheNextLookForWorkers(Runnable callback) {
    afterTheNextLookForWorkers.set(callback);
  }

  /** Runs once, right before the next look for the encoders of every worker. */
  void beforeTheNextLookForEncoders(Runnable callback) {
    beforeTheNextLookForEncoders.set(callback);
  }

  /** Runs once, right after the next answer to which encoders can run a decision. */
  void afterTheNextChoiceOfAnEncoder(Runnable callback) {
    afterTheNextChoiceOfAnEncoder.set(callback);
  }

  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope) {
    runOnce(beforeTheNextLookForEncoders);
    return super.encoders(scope);
  }

  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision) {
    var encoders = super.encoders(scope, decision);
    runOnce(afterTheNextChoiceOfAnEncoder);
    return encoders;
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
    var targets = super.executionTargets(requirements);
    runOnce(afterTheNextLookForWorkers);
    return targets;
  }

  /** Runs once, right after the server stopped the next variant, whose job slot is free by then. */
  void afterTheNextVariantStop(Runnable callback) {
    afterTheNextVariantStop.set(callback);
  }

  @Override
  public void stopVariant(
      StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    super.stopVariant(registration, variantLabel, attemptId);
    runOnce(afterTheNextVariantStop);
  }

  private static void runOnce(AtomicReference<Runnable> callback) {
    Optional.ofNullable(callback.getAndSet(null)).ifPresent(Runnable::run);
  }

  /** Runs once, right after the next answer that no worker refused a start as full. */
  void afterTheNextLookFindsNoRefusal(Runnable callback) {
    afterTheNextLookFindsNoRefusal.set(callback);
  }

  @Override
  public Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    var refusing = super.takeStartRefusedAsFull(registration, jobAttemptId);
    if (refusing.isEmpty()) {
      runOnce(afterTheNextLookFindsNoRefusal);
    }

    return refusing;
  }

  @Override
  public Optional<ExecutionTargetId> takeStopToMakeRoom(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    var taken = super.takeStopToMakeRoom(registration, jobAttemptId);
    var counted =
        looksForAStopToMakeRoom.updateAndGet(
            countdown -> countdown == null ? null : countdown.next());
    if (counted != null
        && counted.left() == 0
        && looksForAStopToMakeRoom.compareAndSet(counted, null)) {
      counted.callback().run();
    }

    return taken;
  }
}
