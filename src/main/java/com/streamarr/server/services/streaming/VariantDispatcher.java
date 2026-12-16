package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.properties.StreamingProperties;
import java.util.Optional;
import java.util.Set;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/** Admission and dispatch for all variants. A replacement attempt bypasses configured capacity. */
@Slf4j
@Builder
final class VariantDispatcher {
  @Getter private final TranscodeExecutor executor;
  @Getter private final RuntimeStreamSessionRegistry registry;
  private final VariantJobRequests requests;
  private final StreamingProperties properties;
  private final TranscodeLimit limit = new TranscodeLimit();

  long freeSlots() {
    return limit.freeSlots(properties, registry);
  }

  Optional<TranscodeLimit.Reservation> reserve(StreamSession session) {
    return limit.tryReserve(session, properties, registry);
  }

  SlotShortage shortage(VariantRequirements requirements) {
    var configured = TranscodeLimit.countsAgainstLimit(requirements.decision()) && freeSlots() <= 0;
    if (executor.availableSlots(requirements) > 0) {
      return SlotShortage.withoutWorkerShortage(configured);
    }

    return SlotShortage.workerJobSlots(configured, executor.executionTargets(requirements));
  }

  static VariantRequirements requirements(StreamSession session, String label) {
    return new VariantRequirements(session.getTranscodeDecision(), session.getPinnedEncoder(label));
  }

  Set<ExecutionTargetId> targets(VariantMedia media) {
    return executor.executionTargets(requirements(media.session(), media.label()));
  }

  boolean hasFreeJobSlot(VariantMedia media) {
    return executor.availableSlots(requirements(media.session(), media.label())) > 0;
  }

  void start(VariantMedia media, int index) {
    install(media, executor.start(newAttempt(media, index)));
  }

  // Failures after acceptance must escape, never consume this target as a refusal.
  Optional<StartRefusal> replace(VariantMedia media, int index, ExecutionTargetId target) {
    TargetedStart start;
    try {
      start = executor.start(newAttempt(media, index), target);
    } catch (TranscodeException failure) {
      // The target refuses a job attempt that cannot be built, as for an unmappable source.
      log.warn(
          "Execution target {} cannot take a job attempt of session {} variant {}: {}",
          target.value(),
          media.id(),
          media.label(),
          failure.getMessage());
      return Optional.of(StartRefusal.INCOMPATIBLE);
    }

    return switch (start) {
      case TargetedStart.Accepted(var accepted) -> {
        install(media, accepted);
        yield Optional.empty();
      }
      case TargetedStart.Refused(var reason) -> Optional.of(reason);
    };
  }

  private TranscodeRequest newAttempt(VariantMedia media, int index) {
    return requests.create(media.session(), media.label(), media.startWithSourceMedia(index));
  }

  private static void install(VariantMedia media, TranscodeHandle accepted) {
    media.jobAttemptStarted(accepted);
    media.session().installAcceptedAttempt(media.label(), accepted);
  }
}
