package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.concurrency.NanoClock;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.SessionDeliveryCleanup;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantWithoutAWorkerEvent;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/** Waits for advertised segment bytes while the lifecycle owner coordinates producer recovery. */
@Slf4j
@Component
@RequiredArgsConstructor
@Builder
public class SegmentDeliveryCoordinator implements SessionDeliveryCleanup {

  private final SegmentStore segmentStore;
  private final ProducerLifecycleService producerLifecycle;
  private final HeldSegmentRequests heldRequests;
  @NonNull private final ApplicationEventPublisher eventPublisher;
  @NonNull private final UnservedSegments unservedSegments;
  @NonNull private final RuntimeStreamSessionRegistry runtimeRegistry;
  @NonNull private final AnsweredWithoutSegmentMetrics answeredWithoutSegment;
  @NonNull private final PassedOverAudioSegments passedOverAudioSegments;
  @NonNull private final NanoClock nanoClock;

  private final ConcurrentHashMap<StreamSessionRegistration, FetchedAudioTrack> fetchedAudioTracks =
      new ConcurrentHashMap<>();

  /**
   * Answers one segment request, applying ADR 0089's on-demand rules once before the wait, so a
   * held request never restarts a stopped variant or moves one a newer request positioned. Past a
   * short copy's end it waits for the session's end (ADR 0052).
   */
  public SegmentDelivery deliver(
      @NonNull StreamSessionRegistration registration, String variantLabel, String segmentName) {
    var refusal = refusal(registration, segmentName);
    if (refusal.isPresent()) {
      return refusal.get();
    }

    var request =
        producerLifecycle.prepareRequestedVariant(registration, variantLabel, segmentName);
    return deliverUntilStored(request, new VideoHold(registration, variantLabel));
  }

  /**
   * Answers one audio rendition's segment request, held while the requested variant's job attempt
   * will write the segment (ADR 0043). Its delivery completes no video variant switch.
   */
  public SegmentDelivery deliverAudioRendition(
      @NonNull StreamSessionRegistration registration,
      int streamIndex,
      @NonNull String segmentName) {
    var refusal = refusal(registration, segmentName);
    if (refusal.isPresent()) {
      return refusal.get();
    }

    var request =
        producerLifecycle.prepareAudioRenditionRequest(registration, streamIndex, segmentName);
    return deliverUntilStored(request, new AudioRenditionHold(streamIndex, request));
  }

  private SegmentDelivery deliverUntilStored(SegmentRequest request, HeldRequest held) {
    var pass = new Pass(request, Optional.empty());
    try (var _ = endOf(request);
        held) {
      while (pass.outcome().isEmpty()) {
        pass = nextPass(pass.request(), held);
      }
    } catch (RuntimeException e) {
      pass.outcome().ifPresent(SegmentDeliveryCoordinator::closeUndelivered);
      throw e;
    }

    return pass.outcome().orElseThrow();
  }

  private RequestEnd endOf(SegmentRequest request) {
    return () -> producerLifecycle.segmentRequestEnded(request);
  }

  private static void closeUndelivered(SegmentDelivery outcome) {
    if (outcome instanceof SegmentDelivery.Ready(var segment)) {
      segment.close();
    }
  }

  private Pass nextPass(SegmentRequest request, HeldRequest held) {
    try (var wake = held.nextWake()) {
      return deliverPass(request, wake, held);
    }
  }

  private Pass deliverPass(
      SegmentRequest request, HeldSegmentRequests.Wake wake, HeldRequest held) {
    var stored = tryRead(request);
    if (stored != null) {
      return new Pass(request, Optional.of(completed(request, stored, held)));
    }

    var passedOver = passedOverDelivery(request);
    if (passedOver.isPresent()) {
      return new Pass(request, Optional.of(completed(request, passedOver.get(), held)));
    }

    var recovery = producerLifecycle.recoverResolved(request);
    var examined = recovery.examined();
    // The pauser reconsiders a variant's holds when a request of it waits, so the demand must name
    // the variant recovery examined by then (ADR 0043).
    held.examined(examined);
    var terminal = terminalDelivery(recovery.result(), examined);
    if (terminal.isPresent()) {
      return new Pass(examined, Optional.of(completed(examined, terminal.get(), held)));
    }

    producerLifecycle.segmentRequestWaits(examined);
    if (!tryAwait(wake, examined) || heldRequests.isShuttingDown()) {
      return new Pass(examined, Optional.of(new SegmentDelivery.Cancelled()));
    }

    return new Pass(examined, Optional.empty());
  }

  // A job attempt that started at or before the segment passed it over, so no job attempt will
  // store it (ADR 0043). A segment stored after the first read still wins, and a terminal answer
  // checks again, because evidence can arrive while recovery runs.
  private Optional<SegmentDelivery> passedOverDelivery(SegmentRequest request) {
    if (!request.isAudioRendition()) {
      return Optional.empty();
    }

    var segmentIndex = SegmentNames.indexOf(request.segmentName());
    if (segmentIndex.isEmpty()) {
      return Optional.empty();
    }

    var streamIndex = request.audioRenditionStreamIndex().orElseThrow();
    if (!passedOverAudioSegments.passedOver(
        request.registration(), streamIndex, segmentIndex.getAsInt())) {
      return Optional.empty();
    }

    var stored = tryRead(request);
    if (stored != null) {
      return Optional.of(stored);
    }

    answeredWithoutSegment.countPassedOver();
    return Optional.of(new SegmentDelivery.PassedOver());
  }

  private Optional<SegmentDelivery> terminalDelivery(
      RecoveryResult result, SegmentRequest examined) {
    return switch (result) {
      case EXHAUSTED ->
          passedOverDelivery(examined).or(() -> Optional.of(reportTheExhaustedRecovery(examined)));
      case NO_WORKER_AVAILABLE, VARIANT_NOT_RUNNING ->
          passedOverDelivery(examined)
              .or(() ->
                  Optional.of(reportTheMissingWorkerUnlessAVideoRequestDecides(result, examined)));
      case FAILED_TERMINALLY, SUPERSEDED, PAST_A_FAILED_COPY ->
          passedOverDelivery(examined).or(() -> Optional.of(unrecoverableDelivery(examined)));
      case HARDWARE_ENCODER_FAILED ->
          passedOverDelivery(examined)
              .or(() -> Optional.of(reportTheFailedHardwareEncoder(examined)));
      case SESSION_GONE, SEGMENT_NOT_ADVERTISED -> Optional.of(new SegmentDelivery.SessionEnded());
      case WAITING, PAST_THE_NORMAL_END -> Optional.empty();
    };
  }

  private SegmentDelivery completed(
      SegmentRequest request, SegmentDelivery outcome, HeldRequest held) {
    if (!(outcome instanceof SegmentDelivery.Ready(var segment))) {
      return outcome;
    }

    try {
      held.complete(request);
      return outcome;
    } catch (RuntimeException e) {
      segment.close();
      throw e;
    }
  }

  private Optional<SegmentDelivery> refusal(
      StreamSessionRegistration registration, String segmentName) {
    if (!SegmentNames.matchesNamingScheme(segmentName)) {
      // Waiting on a name no run can produce would misread the frontier and stall-kill a healthy
      // producer; an unknown name is a 404, never a recovery trigger.
      log.debug(
          "Rejected segment request matching no naming scheme: session {} name {}",
          registration.streamSessionId(),
          segmentName);
      return Optional.of(new SegmentDelivery.SessionEnded());
    }

    // Media that outlasts its probed duration can leave segments past the advertised count in the
    // store; the playlist never lists them, so they are not found rather than served.
    if (!producerLifecycle.advertises(registration, segmentName)) {
      return Optional.of(new SegmentDelivery.SessionEnded());
    }

    return Optional.empty();
  }

  // Only the failure of the variant that the player requests starts a new format attempt, which the
  // player reads once its segment request ends as unrecoverable. A held request for a variant that
  // the player has left just ends (ADR 0044).
  private SegmentDelivery reportTheFailedHardwareEncoder(SegmentRequest request) {
    if (!producerLifecycle.isRequestedVariant(request.registration(), request.variantLabel())) {
      return unrecoverableDelivery(request);
    }

    eventPublisher.publishEvent(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .registration(request.registration())
            .variantLabel(request.variantLabel())
            .build());
    return unrecoverableDelivery(request);
  }

  private SegmentDelivery reportTheExhaustedRecovery(SegmentRequest request) {
    eventPublisher.publishEvent(
        VariantRecoveryExhaustedEvent.builder()
            .registration(request.registration())
            .variantLabel(request.variantLabel())
            .build());
    return reportTheMissingWorker(request);
  }

  // Only a video request starts a variant that does not run, or stops another viewer's left variant
  // on a full worker (ADR 0043, ADR 0089). So an audio request leaves both cases to it.
  private SegmentDelivery reportTheMissingWorkerUnlessAVideoRequestDecides(
      RecoveryResult result, SegmentRequest request) {
    if (request.isAudioRendition()
        && (result == RecoveryResult.VARIANT_NOT_RUNNING
            || producerLifecycle.mayStopALeftVariantFor(request))) {
      return unrecoverableDelivery(request);
    }

    return reportTheMissingWorker(request);
  }

  // While the player can go on in another variant, it may only prepare this one, or it can switch
  // back after a switch that failed (ADR 0089).
  private SegmentDelivery reportTheMissingWorker(SegmentRequest request) {
    var delivery = unrecoverableDelivery(request);
    var registration = request.registration();
    if (delivery instanceof SegmentDelivery.Unrecoverable
        && producerLifecycle.isRequestedVariant(registration, request.variantLabel())
        && !producerLifecycle.servesInAnotherVariant(request)) {
      eventPublisher.publishEvent(
          RequestedVariantWithoutAWorkerEvent.builder()
              .registration(registration)
              .variantLabel(request.variantLabel())
              .build());
    }

    return delivery;
  }

  private SegmentDelivery unrecoverableDelivery(SegmentRequest request) {
    var lastPublication = tryRead(request);
    if (lastPublication != null) {
      return lastPublication;
    }

    return new SegmentDelivery.Unrecoverable();
  }

  @Override
  public void wakeHeldRequests(@NonNull StreamSessionRegistration registration) {
    heldRequests.wakeSession(registration);
  }

  @Override
  public void forgetSession(@NonNull StreamSessionRegistration registration) {
    fetchedAudioTracks.remove(registration);
    passedOverAudioSegments.forgetSession(registration);
    producerLifecycle.forgetRecovery(registration);
  }

  private SegmentDelivery tryRead(SegmentRequest request) {
    var segment = segmentStore.openSegment(request.registration(), request.segmentName());
    if (segment.isEmpty()) {
      return null;
    }

    unservedSegments.served(request.registration(), request.segmentName());
    return new SegmentDelivery.Ready(segment.get());
  }

  // The request took its wake before this check, so a shutdown that begins after it fires the wake.
  private boolean tryAwait(HeldSegmentRequests.Wake wake, SegmentRequest request) {
    if (heldRequests.isShuttingDown()) {
      return false;
    }

    try {
      awaitNextPass(wake, request);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  // A stored segment, an ended job attempt or an ended session fires the wake; only a stall has
  // no event, so the wait ends at the stall deadline. No attempt makes a segment past a short
  // copy's normal end, so only the session's end wakes that request (ADR 0052).
  private void awaitNextPass(HeldSegmentRequests.Wake wake, SegmentRequest request)
      throws InterruptedException {
    if (producerLifecycle.liesPastTheNormalEnd(request.registration(), request.segmentName())) {
      wake.await();
      return;
    }

    awaitWakeOrStall(wake, request);
  }

  // Only a wake or the stall deadline ends this wait, because the next pass can run recovery, which
  // can move the job attempt that another request waits for. The time until the stall is read only
  // once: before recovery tracks a job attempt, every reading is the full time.
  private void awaitWakeOrStall(
      @NonNull HeldSegmentRequests.Wake wake, @NonNull SegmentRequest request)
      throws InterruptedException {
    var untilStall =
        producerLifecycle.timeUntilStall(request.registration(), request.variantLabel());
    var waitStarted = nanoClock.nanoTime();
    var untilAccess = producerLifecycle.timeBetweenAccesses();
    var remaining = untilStall;
    while (remaining.compareTo(untilAccess) > 0) {
      if (wake.await(untilAccess)) {
        return;
      }

      producerLifecycle.countAsAccess(request.registration());
      remaining = untilStall.minusNanos(nanoClock.nanoTime() - waitStarted);
    }

    wake.await(remaining);
  }

  // The outcome is empty while the request waits for its next wake.
  private record Pass(SegmentRequest request, Optional<SegmentDelivery> outcome) {}

  private interface RequestEnd extends AutoCloseable {

    @Override
    void close();
  }

  private interface HeldRequest extends AutoCloseable {

    HeldSegmentRequests.Wake nextWake();

    void examined(SegmentRequest examined);

    void complete(SegmentRequest delivered);

    @Override
    void close();
  }

  private final class VideoHold implements HeldRequest {

    private final StreamSessionRegistration registration;
    private final String variantLabel;

    private VideoHold(StreamSessionRegistration registration, String variantLabel) {
      this.registration = registration;
      this.variantLabel = variantLabel;
    }

    @Override
    public HeldSegmentRequests.Wake nextWake() {
      return heldRequests.nextWake(registration, variantLabel);
    }

    @Override
    public void examined(SegmentRequest examined) {
      // A video request's recovery examines the request itself, so nothing moves.
    }

    @Override
    public void complete(SegmentRequest delivered) {
      producerLifecycle.completeVariantSwitch(delivered);
    }

    @Override
    public void close() {
      // A video request holds no demand to release.
    }
  }

  // An audio rendition's request holds its rendition's next wake and counts as demand on the
  // variant recovery examined, which the player may have switched to while it waited (ADR 0043).
  private final class AudioRenditionHold implements HeldRequest {

    private final StreamSessionRegistration registration;
    private final int streamIndex;
    private String demanded;

    private AudioRenditionHold(int streamIndex, SegmentRequest arrived) {
      this.registration = arrived.registration();
      this.streamIndex = streamIndex;
      this.demanded = arrived.variantLabel();
      heldRequests.holdRenditionDemand(registration, this.demanded);
    }

    @Override
    public HeldSegmentRequests.Wake nextWake() {
      return heldRequests.nextAudioRenditionWake(registration, streamIndex);
    }

    @Override
    public void examined(SegmentRequest examined) {
      if (demanded.equals(examined.variantLabel())) {
        return;
      }

      heldRequests.releaseRenditionDemand(registration, demanded);
      demanded = examined.variantLabel();
      heldRequests.holdRenditionDemand(registration, demanded);
    }

    // No variant switch completes with a rendition's segment (ADR 0043).
    @Override
    public void complete(SegmentRequest delivered) {
      if (SegmentNames.indexOf(delivered.segmentName()).isEmpty()) {
        // An initialization segment carries no audio, so it never changes the fetched track.
        return;
      }

      var fetched =
          fetchedAudioTracks.compute(registration, (_, tracked) -> trackedWhileLive(tracked));
      if (fetched != null) {
        fetched.updateTo(registration, streamIndex);
      }
    }

    @Override
    public void close() {
      heldRequests.releaseRenditionDemand(registration, demanded);
    }

    // A stream session leaves the registry before forgetSession drops its entry, so looking inside
    // the entry's compute never recreates an ended stream session's entry.
    private FetchedAudioTrack trackedWhileLive(FetchedAudioTrack tracked) {
      if (tracked != null || runtimeRegistry.find(registration).isEmpty()) {
        return tracked;
      }

      return new FetchedAudioTrack();
    }
  }

  // The update and the announcement share one monitor per stream session, so the announcements
  // end on the track the client fetched last even when a listener is slow (ADR 0043).
  private final class FetchedAudioTrack {

    private OptionalInt lastStreamIndex = OptionalInt.empty();

    synchronized void updateTo(StreamSessionRegistration registration, int streamIndex) {
      if (lastStreamIndex.isPresent() && lastStreamIndex.getAsInt() == streamIndex) {
        return;
      }

      lastStreamIndex = OptionalInt.of(streamIndex);
      eventPublisher.publishEvent(new FetchedAudioTrackChangedEvent(registration, streamIndex));
    }
  }
}
