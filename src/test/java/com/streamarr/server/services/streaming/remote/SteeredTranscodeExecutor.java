package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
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

  @Override
  public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
    var targets = super.executionTargets(requirements);
    Optional.ofNullable(afterTheNextLookForWorkers.getAndSet(null)).ifPresent(Runnable::run);
    return targets;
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
