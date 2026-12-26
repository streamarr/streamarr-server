package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/** Dispatch for all variants. Each worker counts its own job attempts. */
@Slf4j
@Builder
final class VariantDispatcher {
  private final ConnectedWorkers connectedWorkers;
  @Getter private final JobAttemptControl jobAttemptControl;
  @Getter private final RuntimeStreamSessionRegistry registry;
  private final VariantJobRequests requests;
  private final ViewerStatusPublisher viewerStatusPublisher;

  SlotShortage shortage(VariantRequirements requirements) {
    if (connectedWorkers.availableSlots(requirements) > 0) {
      return SlotShortage.NONE;
    }

    return SlotShortage.workerJobSlots(connectedWorkers.executionTargets(requirements));
  }

  static VariantRequirements requirements(StreamSession session, String label) {
    return new VariantRequirements(
        session.getTranscodeDecision(),
        session.getVariantEncoder(label).map(VariantEncoder::encoder));
  }

  Set<ExecutionTargetId> targets(VariantMedia media) {
    return connectedWorkers.executionTargets(requirements(media.session(), media.label()));
  }

  /** Whether the server chooses the left variant that stops there. Other workers choose it. */
  boolean serverMakesRoomOn(ExecutionTargetId target) {
    return !jobAttemptControl.choosesPausesAndMakesRoom(target);
  }

  /** The workers among these that stop a left variant when a start allows it (ADR 0137). */
  List<ExecutionTargetId> workersThatMakeRoom(Collection<ExecutionTargetId> targets) {
    return targets.stream().filter(jobAttemptControl::choosesPausesAndMakesRoom).toList();
  }

  void start(VariantMedia media, int index) {
    install(media, jobAttemptControl.start(newAttempt(media, index).build()));
  }

  Optional<StartRefusal> startOn(ExecutionTargetId target, VariantMedia media, int index) {
    return startOn(target, media, () -> newAttempt(media, index).build());
  }

  /**
   * Starts on a full worker, which may stop a left variant to run the job attempt (ADR 0089). Only
   * for a worker of {@link #workersThatMakeRoom}.
   */
  Optional<StartRefusal> startMakingRoomOn(
      ExecutionTargetId target, VariantMedia media, int index) {
    return startOn(
        target,
        media,
        () -> newAttempt(media, index).preemptionPolicy(PreemptionPolicy.LEFT_VARIANT).build());
  }

  // Failures after acceptance must escape, never consume this target as a refusal.
  private Optional<StartRefusal> startOn(
      ExecutionTargetId target, VariantMedia media, Supplier<TranscodeRequest> attempt) {
    TargetedStart start;
    try {
      start = jobAttemptControl.start(attempt.get(), target);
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

  private TranscodeRequest.TranscodeRequestBuilder newAttempt(VariantMedia media, int index) {
    return requests
        .create(media.session(), media.label(), media.startWithSourceMedia(index))
        .viewerStatusSource(viewerStatusPublisher.sourceFor(media.registration(), media.label()));
  }

  void seekStarted(VariantMedia media, SegmentRequest starting) {
    media.seekStarted(starting);
    viewerStatusPublisher.seekStarted(starting, media.endOf(starting.segmentName()));
  }

  private static void install(VariantMedia media, TranscodeHandle accepted) {
    media.jobAttemptStarted(accepted);
    media.session().installAcceptedAttempt(media.label(), accepted);
  }
}
