package com.streamarr.server.services.streaming;

import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

/** Waits for advertised segment bytes while the lifecycle owner coordinates producer recovery. */
@Slf4j
@Builder
public class SegmentDeliveryCoordinator {

  private final SegmentStore segmentStore;
  private final ProducerLifecycleService producerLifecycle;
  private final HeldSegmentRequests heldRequests;
  @NonNull private final ApplicationEventPublisher eventPublisher;
  @NonNull private final UnservedSegments unservedSegments;

  /**
   * Answers one segment request, applying ADR 0089's on-demand rules once before the wait, so a
   * held request never restarts a stopped variant or moves one a newer request positioned. Past a
   * short copy's end it waits for the session's end (ADR 0052).
   */
  public SegmentDelivery deliver(UUID sessionId, String variantLabel, String segmentName) {
    var refusal = refusal(sessionId, segmentName);
    if (refusal.isPresent()) {
      return refusal.get();
    }

    var request = producerLifecycle.prepareRequestedVariant(sessionId, variantLabel, segmentName);
    return deliverUntilStored(
        request, () -> heldRequests.nextWake(sessionId, variantLabel), this::completeVideo);
  }

  /**
   * Answers one audio rendition's segment request, held while the requested variant's job attempt
   * will write the segment (ADR 0043). Its delivery completes no video variant switch.
   */
  public SegmentDelivery deliverAudioRendition(
      @NonNull UUID sessionId, int streamIndex, @NonNull String segmentName) {
    var refusal = refusal(sessionId, segmentName);
    if (refusal.isPresent()) {
      return refusal.get();
    }

    var request =
        producerLifecycle.prepareAudioRenditionRequest(sessionId, streamIndex, segmentName);
    return deliverAudioUntilStored(request, streamIndex);
  }

  private SegmentDelivery deliverUntilStored(
      SegmentRequest request,
      Supplier<HeldSegmentRequests.Wake> wakeSource,
      Consumer<SegmentRequest> completion) {
    while (true) {
      try (var wake = wakeSource.get()) {
        var outcome = deliverPass(request, wake, completion);
        if (outcome != null) {
          return outcome;
        }
      }
    }
  }

  // Every pass resolves the request to the variant the player requests now, which may have
  // switched while the request waited: the requested variant's job attempt writes every rendition,
  // and its demand keeps seek priority from holding back or yielding that attempt (ADR 0043).
  private SegmentDelivery deliverAudioUntilStored(SegmentRequest request, int streamIndex) {
    var demanded = request.variantLabel();
    heldRequests.holdRenditionDemand(request.sessionId(), demanded);
    try {
      while (true) {
        request = producerLifecycle.resolveAudioRenditionRequest(request);
        if (!demanded.equals(request.variantLabel())) {
          heldRequests.releaseRenditionDemand(request.sessionId(), demanded);
          demanded = request.variantLabel();
          heldRequests.holdRenditionDemand(request.sessionId(), demanded);
        }

        try (var wake = heldRequests.nextAudioRenditionWake(request.sessionId(), streamIndex)) {
          var outcome = deliverPass(request, wake, this::completeAudioRendition);
          if (outcome != null) {
            return outcome;
          }
        }
      }
    } finally {
      heldRequests.releaseRenditionDemand(request.sessionId(), demanded);
    }
  }

  // One delivery pass: a stored segment ends the request; otherwise the request tells seek
  // priority it waits and holds its wake until the next stored segment, ended job attempt or
  // stall deadline.
  private SegmentDelivery deliverPass(
      SegmentRequest request, HeldSegmentRequests.Wake wake, Consumer<SegmentRequest> completion) {
    var outcome = deliverOnce(request);
    if (outcome != null) {
      return completed(request, outcome, completion);
    }

    producerLifecycle.segmentRequestWaits(request);
    if (!tryAwait(wake, request)) {
      return new SegmentDelivery.Cancelled();
    }

    return null;
  }

  private void completeVideo(SegmentRequest request) {
    producerLifecycle.segmentDelivered(request);
    producerLifecycle.completeVariantSwitch(request);
  }

  // A rendition's segment is no video delivery, so no variant switch completes with it (ADR 0043).
  private void completeAudioRendition(SegmentRequest request) {
    producerLifecycle.segmentDelivered(request);
  }

  private SegmentDelivery completed(
      SegmentRequest request, SegmentDelivery outcome, Consumer<SegmentRequest> completion) {
    if (!(outcome instanceof SegmentDelivery.Ready(var segment))) {
      return outcome;
    }

    try {
      completion.accept(request);
      return outcome;
    } catch (RuntimeException e) {
      segment.close();
      throw e;
    }
  }

  private Optional<SegmentDelivery> refusal(UUID sessionId, String segmentName) {
    if (!SegmentNames.matchesNamingScheme(segmentName)) {
      // Waiting on a name no run can produce would misread the frontier and stall-kill a healthy
      // producer; an unknown name is a 404, never a recovery trigger.
      log.debug(
          "Rejected segment request matching no naming scheme: session {} name {}",
          sessionId,
          segmentName);
      return Optional.of(new SegmentDelivery.SessionEnded());
    }

    // Media that outlasts its probed duration can leave segments past the advertised count in the
    // store; the playlist never lists them, so they are not found rather than served.
    if (producerLifecycle.isUnadvertisedMediaSegment(sessionId, segmentName)) {
      return Optional.of(new SegmentDelivery.SessionEnded());
    }

    return Optional.empty();
  }

  /**
   * One delivery pass. Returns a terminal {@link SegmentDelivery} outcome, or {@code null} to mean
   * "re-observe after the next wake".
   */
  private SegmentDelivery deliverOnce(SegmentRequest request) {
    var ready = tryRead(request.sessionId(), request.segmentName());
    if (ready != null) {
      return ready;
    }

    return switch (producerLifecycle.recover(request)) {
      case EXHAUSTED, VARIANT_NOT_RUNNING, SUPERSEDED, PAST_A_FAILED_COPY ->
          unrecoverableDelivery(request.sessionId(), request.segmentName());
      case HARDWARE_ENCODER_FAILED -> continueInSoftware(request);
      case SESSION_GONE, SEGMENT_NOT_ADVERTISED -> new SegmentDelivery.SessionEnded();
      case WAITING, PAST_THE_NORMAL_END -> null;
    };
  }

  // Only the variant that the player requests continues on the software encoder; the player reads
  // the new format attempt once its segment request ends as unrecoverable. A held request for a
  // variant that the player has left just ends (ADR 0044).
  private SegmentDelivery continueInSoftware(SegmentRequest request) {
    if (!producerLifecycle.isRequestedVariant(request.sessionId(), request.variantLabel())) {
      return unrecoverableDelivery(request.sessionId(), request.segmentName());
    }

    eventPublisher.publishEvent(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .streamSessionId(request.sessionId())
            .variantLabel(request.variantLabel())
            .build());
    return unrecoverableDelivery(request.sessionId(), request.segmentName());
  }

  private SegmentDelivery unrecoverableDelivery(UUID sessionId, String segmentName) {
    var lastPublication = tryRead(sessionId, segmentName);
    if (lastPublication != null) {
      return lastPublication;
    }

    return new SegmentDelivery.Unrecoverable();
  }

  /** Drops recovery state after session destruction and wakes the session's held requests. */
  public void forgetSession(UUID sessionId) {
    producerLifecycle.forgetRecovery(sessionId);
    heldRequests.wakeSession(sessionId);
  }

  private SegmentDelivery tryRead(UUID sessionId, String segmentName) {
    var segment = segmentStore.openSegment(sessionId, segmentName);
    if (segment.isEmpty()) {
      return null;
    }

    unservedSegments.served(sessionId, segmentName);
    return new SegmentDelivery.Ready(segment.get());
  }

  private boolean tryAwait(HeldSegmentRequests.Wake wake, SegmentRequest request) {
    try {
      awaitNextPass(wake, request);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  // A stored segment, an ended job attempt or a destroyed session fires the wake; only a stall has
  // no event, so the wait ends at the stall deadline. No attempt makes a segment past a short
  // copy's normal end, so only the session's end wakes that request (ADR 0052).
  private void awaitNextPass(HeldSegmentRequests.Wake wake, SegmentRequest request)
      throws InterruptedException {
    if (producerLifecycle.liesPastTheNormalEnd(request.sessionId(), request.segmentName())) {
      wake.await();
      return;
    }

    wake.await(producerLifecycle.timeUntilStall(request.sessionId(), request.variantLabel()));
  }
}
