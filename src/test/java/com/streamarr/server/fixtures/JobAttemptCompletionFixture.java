package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.Registrations.reg;

import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.streamsession.ShortCopyListener;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;

/** A worker's report that the job attempt running a variant completed, as the server takes it. */
public final class JobAttemptCompletionFixture {

  private JobAttemptCompletionFixture() {}

  /**
   * Announces the completion of the job attempt that runs the variant, the default one unless
   * named, then ends the attempt: a worker's completion is announced before its job attempt ends.
   */
  @Builder(builderMethodName = "runningAttemptCompletion", buildMethodName = "complete")
  public static JobAttemptCompletedEvent completeTheRunningAttempt(
      StreamingRig rig,
      FakeRuntimeStreamSessionRegistry runtimeRegistry,
      FakeTranscodeExecutor transcodeExecutor,
      UUID sessionId,
      String variantLabel,
      SourceEndedEarly sourceEndedEarly) {
    var label = variantLabel == null ? StreamSession.defaultVariant() : variantLabel;
    var attempt =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(session -> session.getVariantHandle(label))
            .orElseThrow();
    var completion =
        JobAttemptCompletedEvent.builder()
            .registration(reg(sessionId))
            .jobAttemptId(attempt.attemptId())
            .variantLabel(label)
            .startSequenceNumber(attempt.startSequenceNumber())
            .sourceEndedEarly(Optional.ofNullable(sourceEndedEarly))
            .build();
    rig.passedOverAudioSegments().onJobAttemptCompleted(completion);
    new ShortCopyListener(rig.lifecycle(), new CapturingEventPublisher())
        .onJobAttemptCompleted(completion);
    transcodeExecutor.markDead(sessionId, label);
    return completion;
  }
}
