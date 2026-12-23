package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.events.library.UnmeasuredCopyStartedEvent;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Owns every producer mutation of a stream session, serialized on this service's per-session mutex,
 * startup included, since the session is published before its producers start. A thread holds at
 * most one session's mutex: it releases its own before taking a free one to stop a left variant.
 */
public class ProducerLifecycleService {

  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<UUID> sessionMutex;
  private final ApplicationEventPublisher eventPublisher;
  private final SeekPriority seekPriority;
  private final UnservedSegments unservedSegments;
  private final Clock clock;
  private final VariantDispatcher dispatch;
  private final VariantMedia.Source media;
  private final Duration timeBetweenAccesses;
  private final AtomicLong requestArrivals = new AtomicLong();
  private final ConcurrentHashMap<StreamSessionRegistration, SessionVariants> sessions =
      new ConcurrentHashMap<>();

  // The start that holds a stream session identifier until its delivery cleanup has run, and no
  // later start gets it before. A late hardware failure of an earlier start needs this, because
  // playback still finds a stream session by its identifier (ADR 0129).
  private final ConcurrentHashMap<UUID, StreamSessionRegistration> registrationByHeldIdentifier =
      new ConcurrentHashMap<>();

  @Builder
  private ProducerLifecycleService(
      TranscodeExecutor transcodeExecutor,
      SegmentStore segmentStore,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      MutexFactory<UUID> sessionMutex,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull SeekPriority seekPriority,
      @NonNull UnservedSegments unservedSegments,
      Clock clock) {
    this.runtimeRegistry = runtimeRegistry;
    this.sessionMutex = sessionMutex;
    this.eventPublisher = eventPublisher;
    this.seekPriority = seekPriority;
    this.unservedSegments = unservedSegments;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.media = new VariantMedia.Source(segmentStore, properties, seekPriority);
    this.timeBetweenAccesses = properties.sessionTimeout().dividedBy(2);
    var requests = new VariantJobRequests(session -> MediaSegmentTimelines.of(session, properties));
    this.dispatch =
        VariantDispatcher.builder()
            .executor(transcodeExecutor)
            .registry(runtimeRegistry)
            .requests(requests)
            .build();
  }

  @FunctionalInterface
  private interface SessionVariantsLookup {
    Optional<SessionVariants> find();
  }

  // The only way to create an owner. Every registry removal holds the same session mutex, so the
  // lookup creates an owner only while the registry holds its stream session.
  private <T> T withSessionVariants(
      StreamSessionRegistration registration, Function<SessionVariantsLookup, T> action) {
    return withSessionLock(
        registration.streamSessionId(),
        () ->
            action.apply(() ->
                runtimeRegistry
                    .find(registration)
                    .map(_ ->
                        sessions.computeIfAbsent(
                            registration, _ -> new SessionVariants(dispatch, clock)))));
  }

  private void runWithSessionVariants(
      StreamSessionRegistration registration, Consumer<SessionVariantsLookup> action) {
    withSessionVariants(
        registration,
        lookup -> {
          action.accept(lookup);
          return null;
        });
  }

  // Also for readers without the lock, which ask for the last requested variant until the delivery
  // cleanup has run. The record therefore stays until then.
  private Optional<VariantSwitches> switchesOf(StreamSessionRegistration registration) {
    return Optional.ofNullable(sessions.get(registration)).map(SessionVariants::switches);
  }

  private Optional<VariantSwitchState> selection(StreamSessionRegistration registration) {
    return switchesOf(registration).flatMap(VariantSwitches::selection);
  }

  private boolean isNewest(SegmentRequest request) {
    return switchesOf(request.registration())
        .filter(switches -> switches.newest(request))
        .isPresent();
  }

  private boolean noSwitchPending(SegmentRequest delivered) {
    return switchesOf(delivered.registration())
        .filter(switches -> switches.noSwitchPending(delivered))
        .isPresent();
  }

  private void dropCandidate(StreamSessionRegistration registration) {
    switchesOf(registration).ifPresent(VariantSwitches::dropCandidate);
  }

  /**
   * A recovery answer with the request recovery examined under the session lock, which an audio
   * rendition's request may resolve to the variant the player requests now, not the one it arrived
   * with (ADR 0043).
   */
  public record Recovery(@NonNull RecoveryResult result, @NonNull SegmentRequest examined) {}

  /**
   * Waits, replaces or exhausts under the session mutex; a superseded request never relocates or
   * resumes the variant (ADR 0019). Also answers the request it examined: an audio rendition's may
   * resolve to the variant the player requests now (ADR 0043).
   */
  public Recovery recoverResolved(@NonNull SegmentRequest request) {
    var registration = request.registration();
    var first =
        withSessionVariants(
            registration,
            lookup -> doRecover(request, new LeftVariantReclaim.MayAskForRoom(), lookup));
    if (!(first.settled() instanceof VariantLifecycle.NeedsRoom needsRoom)) {
      return first.answer();
    }

    var claim = needsRoom.copyClaim();
    try {
      return withSessionVariantsAfterReclaim(
          registration,
          needsRoom.shortage(),
          (stopped, lookup) -> {
            // Under the lock that settles the reclaim, so no request waits on its ended claim.
            claim.ifPresent(VariantLifecycle.CopyClaim::release);
            return doRecover(request, LeftVariantReclaim.afterStop(needsRoom, stopped), lookup)
                .answer();
          });
    } finally {
      // A stop that fails never reaches that pass.
      claim.ifPresent(VariantLifecycle.CopyClaim::release);
    }
  }

  // One recovery pass: the request it examined and where it settled. Only a first pass may ask
  // its caller to make room, and that caller makes room instead of answering.
  private record RecoveryPass(
      @NonNull SegmentRequest examined, @NonNull VariantLifecycle.Settled settled) {

    private static RecoveryPass answered(RecoveryResult result, SegmentRequest examined) {
      return new RecoveryPass(examined, new VariantLifecycle.Finished(result));
    }

    private Recovery answer() {
      return switch (settled) {
        case VariantLifecycle.Finished(var result) -> new Recovery(result, examined);
        case VariantLifecycle.NeedsRoom _ ->
            throw new IllegalStateException("A recovery pass that needs room has no answer");
      };
    }
  }

  // Resolve the stream and its current audio writer again after releasing the requester mutex.
  private RecoveryPass doRecover(
      SegmentRequest prepared, LeftVariantReclaim reclaim, SessionVariantsLookup lookup) {
    var request = resolvedToRequestedVariant(prepared);
    var registration = request.registration();
    var session = runtimeRegistry.find(registration).orElse(null);
    if (session == null) {
      return RecoveryPass.answered(RecoveryResult.SESSION_GONE, request);
    }

    // A held request keeps the producer it waits for from going idle.
    runtimeRegistry.touch(registration, clock.instant());
    if (!session.offersVariant(request.variantLabel())) {
      return RecoveryPass.answered(RecoveryResult.SESSION_GONE, request);
    }

    var variant = media.of(session, request.variantLabel());
    var settled =
        lookup
            .find()
            .map(owner -> owner.recover(variant, request, reclaim))
            .orElse(new VariantLifecycle.Finished(RecoveryResult.SESSION_GONE));
    return new RecoveryPass(request, settled);
  }

  // Stops another stream session's left variant with no session mutex held, then runs the next
  // step under this stream session's lock, which learns whether a left variant stopped. A stream
  // session that ended since the look at the job slots needs no room.
  private <T> T withSessionVariantsAfterReclaim(
      StreamSessionRegistration registration,
      SlotShortage shortage,
      BiFunction<Boolean, SessionVariantsLookup, T> next) {
    var search =
        new RoomSearch(
            registration.streamSessionId(),
            shortage,
            () -> runtimeRegistry.find(registration).isPresent());
    var stopped =
        shortage.any()
            && search.stillNeeded().getAsBoolean()
            && stopLeftVariantOfAnotherStreamSession(search);
    return withSessionVariants(registration, lookup -> next.apply(stopped, lookup));
  }

  /**
   * Restarts the stall clock of the variant's running job attempt when its worker reports that the
   * attempt's output advanced (ADR 0037), even before any request has needed recovery. Progress of
   * any other job attempt changes nothing.
   */
  void restartStallClock(
      @NonNull StreamSessionRegistration registration,
      @NonNull String variantLabel,
      @NonNull UUID attemptId) {
    runWithSessionVariants(
        registration,
        lookup -> {
          var variant =
              runtimeRegistry
                  .find(registration)
                  .map(current -> media.of(current, variantLabel))
                  .orElse(null);
          if (variant == null) {
            return;
          }

          var current = variant.current(attemptId);
          if (current.isEmpty()) {
            return;
          }

          lookup.find().ifPresent(owner -> owner.lifecycle(variant).progress(current.get()));
        });
  }

  /**
   * How long a held segment request can wait for a wake before recovery must look at the variant
   * again: until the variant's tracked job attempt counts as stalled. Before recovery tracks a job
   * attempt of the variant, the startup stall threshold bounds the wait.
   */
  public Duration timeUntilStall(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    return withSessionLock(
        registration.streamSessionId(),
        () -> {
          var owner = sessions.get(registration);
          if (owner == null) {
            return media.untrackedTimeout();
          }

          return runtimeRegistry
              .find(registration)
              .map(current -> owner.timeUntilStall(media.of(current, variantLabel)))
              .orElseGet(media::untrackedTimeout);
        });
  }

  /**
   * The longest timed wait of a held segment request before it counts as access again: half the
   * session timeout, which leaves room for delays before a sweep finds the stream session idle.
   */
  public Duration timeBetweenAccesses() {
    return timeBetweenAccesses;
  }

  /** Counts a held segment request as access, as recovery does, without looking at its variant. */
  public void countAsAccess(@NonNull StreamSessionRegistration registration) {
    runtimeRegistry.touch(registration, clock.instant());
  }

  void registerHls(@NonNull StreamSession session) {
    if (!tryRegister(session)) {
      throw new IllegalStateException(
          "Stream session " + session.getSessionId() + " is still registered or awaiting cleanup");
    }
  }

  // Refuses a stream ID until its earlier stream session's delivery cleanup has run, so no
  // lifecycle state of one registration reaches the next.
  boolean tryRegister(@NonNull StreamSession session) {
    return withSessionLock(session.getSessionId(), () -> registerAsHolder(session));
  }

  // The identifier has its holder before the registry shows the stream session, so a report of an
  // earlier start never finds the new one without its holder.
  private boolean registerAsHolder(StreamSession session) {
    var id = session.getSessionId();
    if (registrationByHeldIdentifier.putIfAbsent(id, session.getRegistration()) != null) {
      return false;
    }

    if (!runtimeRegistry.register(session)) {
      registrationByHeldIdentifier.remove(id);
      return false;
    }

    createEntriesOf(session);
    return true;
  }

  // Only here, under the lock that the end of the stream session takes too, so an entry never comes
  // after its only removal.
  private void createEntriesOf(StreamSession started) {
    if (started.getDelivery() != StreamDelivery.HLS) {
      return;
    }

    media.store().startSession(started.getRegistration());
    unservedSegments.streamSessionStarts(started.getRegistration());
  }

  public void forgetRecovery(@NonNull StreamSessionRegistration registration) {
    withSessionLock(registration.streamSessionId(), () -> forget(registration));
  }

  private void forget(StreamSessionRegistration registration) {
    sessions.remove(registration);
    registrationByHeldIdentifier.remove(registration.streamSessionId(), registration);
  }

  /**
   * Starts the variant the multivariant playlist lists first at the session's current segment (ADR
   * 0089).
   */
  public StreamSession startFirstListedVariant(StreamSession session) {
    var registration = session.getRegistration();
    var sessionId = registration.streamSessionId();
    var shortage =
        dispatch.shortage(
            VariantDispatcher.requirements(session, VariantMedia.firstListed(session)));
    var started =
        withSessionVariantsAfterReclaim(
            registration,
            shortage,
            (_, lookup) -> {
              var current =
                  runtimeRegistry
                      .find(registration)
                      .orElseThrow(() -> new SessionNotFoundException(sessionId));
              var variant = media.of(current, VariantMedia.firstListed(current));
              lookup
                  .find()
                  .orElseThrow(() -> new SessionNotFoundException(sessionId))
                  .lifecycle(variant)
                  .startFirst(variant);
              return current;
            });
    publishUnmeasuredCopyStart(started);
    return started;
  }

  // Published after the copy's job attempt is dispatched and outside the session mutex. A worker
  // accepts no bitrate scan chunk from the start of a job attempt, so no chunk of the scan that
  // the library then moves forward starts on the job attempt's worker (ADR 0054).
  private void publishUnmeasuredCopyStart(StreamSession session) {
    if (!session.getTranscodeDecision().transcodeMode().copiesVideo()
        || session.getMediaProbe().streamMeasurements().isPresent()) {
      return;
    }

    eventPublisher.publishEvent(new UnmeasuredCopyStartedEvent(session.getMediaFileId()));
  }

  /**
   * Applies the on-demand rules of ADR 0089 to one segment request under one session lock; only the
   * newest media-segment request makes room. Returns the request numbered in order of arrival,
   * which the caller passes to every later {@link #recoverResolved}.
   */
  public SegmentRequest prepareRequestedVariant(
      @NonNull StreamSessionRegistration registration, String variantLabel, String segmentName) {
    var prepared =
        withSessionVariants(
            registration,
            lookup -> {
              var request =
                  SegmentRequest.builder()
                      .registration(registration)
                      .variantLabel(variantLabel)
                      .segmentName(segmentName)
                      .arrival(requestArrivals.incrementAndGet())
                      .build();
              return doPrepareRequestedVariant(request, lookup);
            });
    var shortage = prepared.shortage();
    if (shortage.isEmpty() || !isNewest(prepared.request())) {
      return prepared.request();
    }

    return withSessionVariantsAfterReclaim(
        registration,
        shortage.get(),
        (_, lookup) -> {
          retryOnDemandStart(prepared.request(), lookup);
          return prepared.request();
        });
  }

  private record PreparedRequest(
      @NonNull SegmentRequest request, @NonNull Optional<SlotShortage> shortage) {}

  private PreparedRequest doPrepareRequestedVariant(
      SegmentRequest request, SessionVariantsLookup lookup) {
    var played = playedVariant(request);
    SegmentNames.indexOf(request.segmentName())
        .ifPresent(index -> requestMedia(request, index, lookup));

    var refused = tryStartVariantOnDemand(request, lookup);
    if (refused.isEmpty() || !isNewest(request)) {
      return new PreparedRequest(request, Optional.empty());
    }

    played.ifPresent(variant -> keepSuspended(request.registration(), variant));
    if (!refused.get().any()) {
      return new PreparedRequest(request, Optional.empty());
    }

    // Dispatch and local reclaim may have changed which worker can free a slot.
    var remaining =
        runtimeRegistry
            .find(request.registration())
            .map(current ->
                dispatch.shortage(VariantDispatcher.requirements(current, request.variantLabel())))
            .filter(SlotShortage::any);
    return new PreparedRequest(request, remaining);
  }

  private record PlayedVariant(@NonNull String label, @NonNull TranscodeHandle handle) {}

  // The producing variant that a switch away from it may stop before a worker refuses the start.
  private Optional<PlayedVariant> playedVariant(SegmentRequest request) {
    var registration = request.registration();
    return selection(registration)
        .flatMap(VariantSwitchState::playingLabel)
        .filter(label -> !label.equals(request.variantLabel()))
        .flatMap(label ->
            runtimeRegistry
                .find(registration)
                .flatMap(session -> session.getVariantHandle(label))
                .filter(handle -> handle.status() == TranscodeStatus.ACTIVE)
                .map(handle -> new PlayedVariant(label, handle)));
  }

  // A refused switch keeps the played variant it stopped as suspended, so the player resumes it
  // as a suspended stream session resumes (ADR 0019).
  private void keepSuspended(StreamSessionRegistration registration, PlayedVariant played) {
    var session =
        runtimeRegistry
            .find(registration)
            .filter(current -> current.getVariantHandle(played.label()).isEmpty());
    if (session.isEmpty()) {
      return;
    }

    session
        .get()
        .setVariantHandle(played.label(), played.handle().withStatus(TranscodeStatus.SUSPENDED));
    runtimeRegistry.save(session.get());
  }

  private void requestMedia(SegmentRequest request, int index, SessionVariantsLookup lookup) {
    var found = offered(request);
    if (found.isEmpty()) {
      return;
    }

    seekPriority.mediaSegmentRequested(request.sessionId(), index);
    var owner = lookup.find();
    if (owner.isEmpty()) {
      return;
    }

    if (owner.get().switches().requested(request)) {
      eventPublisher.publishEvent(new RequestedVariantChangedEvent(found.get().registration()));
    }

    offered(request).ifPresent(variant -> owner.get().keepForSwitchBack(variant, index));
  }

  private Optional<VariantMedia> offered(SegmentRequest request) {
    return runtimeRegistry
        .find(request.registration())
        .filter(current -> current.offersVariant(request.variantLabel()))
        .map(current -> media.of(current, request.variantLabel()));
  }

  private Optional<SlotShortage> tryStartVariantOnDemand(
      SegmentRequest request, SessionVariantsLookup lookup) {
    var variant = offered(request);
    if (variant.isEmpty()) {
      return Optional.empty();
    }

    return lookup.find().flatMap(owner -> owner.startOnDemand(variant.get(), request));
  }

  private void retryOnDemandStart(SegmentRequest request, SessionVariantsLookup lookup) {
    if (isNewest(request)) {
      tryStartVariantOnDemand(request, lookup);
    }
  }

  /**
   * Numbers an audio rendition's segment request under the session lock, as {@link
   * #prepareRequestedVariant} numbers a variant's, without positioning any variant: the requested
   * variant's job attempt writes every rendition (ADR 0043).
   */
  public SegmentRequest prepareAudioRenditionRequest(
      @NonNull StreamSessionRegistration registration,
      int streamIndex,
      @NonNull String segmentName) {
    var storedName = SegmentNames.storedAudioRenditionSegmentName(streamIndex, segmentName);
    return withSessionVariants(
        registration,
        lookup -> {
          var request =
              SegmentRequest.builder()
                  .registration(registration)
                  .variantLabel(requestedVariantOr(registration))
                  .segmentName(storedName)
                  .audioRenditionStreamIndex(OptionalInt.of(streamIndex))
                  .arrival(requestArrivals.incrementAndGet())
                  .build();
          startTheFirstProducer(request, lookup);
          return request;
        });
  }

  // A stream session that started again from its signed decisions has no producer until a segment
  // request starts one, and a player with video buffered asks for audio first (ADR 0119).
  private void startTheFirstProducer(SegmentRequest request, SessionVariantsLookup lookup) {
    var withoutAProducer =
        runtimeRegistry
            .find(request.registration())
            .filter(session -> session.getVariantHandles().isEmpty());
    if (withoutAProducer.isPresent()) {
      tryStartVariantOnDemand(request, lookup);
    }
  }

  // An audio rendition's request belongs to the variant the player requests now, keeping its
  // arrival and its rendition; a video request's variant is the request's own. Recovery resolves
  // under the session lock, so the resolution holds through the look (ADR 0043).
  private SegmentRequest resolvedToRequestedVariant(SegmentRequest request) {
    if (!request.isAudioRendition()) {
      return request;
    }

    return SegmentRequest.builder()
        .registration(request.registration())
        .variantLabel(requestedVariantOr(request.registration()))
        .segmentName(request.segmentName())
        .audioRenditionStreamIndex(request.audioRenditionStreamIndex())
        .arrival(request.arrival())
        .build();
  }

  // The requested variant of the session, or the default variant once the session is gone, so a
  // stored rendition segment still serves and recovery then answers SESSION_GONE.
  private String requestedVariantOr(StreamSessionRegistration registration) {
    return runtimeRegistry
        .find(registration)
        .map(this::requestedVariant)
        .orElse(StreamSession.defaultVariant());
  }

  /**
   * Stops another stream session's left variant when no slot is free for a producer with this
   * decision, as a left variant never keeps a session from playing (ADR 0089). The caller holds no
   * session mutex. Answers whether it stopped one.
   */
  boolean stopLeftVariantOfAnotherStreamSession(UUID sessionId, TranscodeDecision decision) {
    var shortage = dispatch.shortage(VariantRequirements.initial(decision));
    return stopLeftVariantOfAnotherStreamSession(new RoomSearch(sessionId, shortage, () -> true));
  }

  // Answers whether it stopped one. It takes another stream session's mutex only when that mutex is
  // free, so it never waits on another stream session's work. A caller that held its own mutex
  // would keep two stream sessions that look for room at once from taking each other's mutex.
  private boolean stopLeftVariantOfAnotherStreamSession(RoomSearch search) {
    if (sessionMutex.isAnyMutexHeldByCurrentThread()) {
      throw new IllegalStateException(
          "A stream session mutex is held while stopping another stream session's left variant");
    }

    if (!search.shortage().any()) {
      return false;
    }

    for (var other : candidates()) {
      if (!other.streamSessionId().equals(search.streamSessionId())
          && tryStopLeftVariant(other, search)) {
        return true;
      }
    }

    return false;
  }

  private List<StreamSessionRegistration> candidates() {
    return sessions.entrySet().stream()
        .filter(session -> session.getValue().switches().candidate())
        .map(Map.Entry::getKey)
        .toList();
  }

  private boolean tryStopLeftVariant(StreamSessionRegistration registration, RoomSearch search) {
    var lock = sessionMutex.getMutex(registration.streamSessionId());
    if (!lock.tryLock()) {
      return false;
    }

    try {
      return doStopLeftVariant(registration, search);
    } finally {
      lock.unlock();
    }
  }

  private boolean doStopLeftVariant(StreamSessionRegistration registration, RoomSearch search) {
    var session = runtimeRegistry.find(registration);
    var owner = sessions.get(registration);
    if (session.isEmpty() || owner == null) {
      dropCandidate(registration);
      return false;
    }

    var current = session.get();
    return owner.stopLeft(media.of(current, requestedVariant(current)), search);
  }

  /** The request waits for its segment, so no seek pauses the job attempt that produces it. */
  public void segmentRequestWaits(SegmentRequest waiting) {
    runtimeRegistry
        .find(waiting.registration())
        .ifPresent(session -> seekPriority.segmentRequestWaits(session, waiting.variantLabel()));
  }

  /**
   * Ends the seek that the request started. Called once for each segment request when it ends, with
   * its segment, without it or with a failure.
   */
  public void segmentRequestEnded(@NonNull SegmentRequest ended) {
    seekPriority.segmentRequestEnded(ended);
  }

  /**
   * Whether the variant is the one that the player requests: the variant of the stream session's
   * newest media-segment request, or any variant before the player requests a media segment. No
   * variant of an earlier start is, while a later start holds the stream session identifier.
   */
  public boolean isRequestedVariant(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    var requested =
        selection(registration)
            .map(state -> state.requestedLabel().equals(variantLabel))
            .orElse(true);
    return requested && !anotherStartHoldsTheIdentifierOf(registration);
  }

  private boolean anotherStartHoldsTheIdentifierOf(StreamSessionRegistration registration) {
    var holder = registrationByHeldIdentifier.get(registration.streamSessionId());
    return holder != null && !holder.equals(registration);
  }

  /**
   * Once the player received the request's segment, stops every other video variant when the
   * request's variant is the newest request's and it arrived no earlier than the switch to it (ADR
   * 0089). A delivery from a left variant or an earlier switch to the same variant changes nothing.
   */
  public void completeVariantSwitch(SegmentRequest delivered) {
    if (SegmentNames.indexOf(delivered.segmentName()).isEmpty() || noSwitchPending(delivered)) {
      return;
    }

    var registration = delivered.registration();
    withSessionLock(
        registration.streamSessionId(),
        () -> {
          var owner = sessions.get(registration);
          if (owner != null) {
            offered(delivered).ifPresent(variant -> owner.completeSwitch(variant, delivered));
          }
        });
  }

  /**
   * Suspends a session that no request reached since the cutoff, and answers whether it did. A
   * request that arrives after the check waits for the session mutex before it looks for a job
   * attempt, so it finds the session suspended and resumes it.
   */
  public boolean suspendIfLastAccessedBefore(@NonNull UUID sessionId, @NonNull Instant cutoff) {
    return withSessionLock(sessionId, () -> doSuspend(sessionId, cutoff));
  }

  private boolean doSuspend(UUID sessionId, Instant cutoff) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null || !session.getLastAccessedAt().isBefore(cutoff)) {
      return false;
    }

    var registration = session.getRegistration();
    dispatch.getExecutor().stop(registration);
    dropCandidate(registration);
    session.suspendActiveVariants();
    runtimeRegistry.save(session);
    session
        .getVariantHandles()
        .keySet()
        .forEach(label -> seekPriority.variantChanged(session, label));
    return true;
  }

  /**
   * Removes the session from the registry under the session mutex and returns it, so an in-flight
   * replace either completes (and its saved session is removed here) or observes the removal — a
   * destroyed session can never be resurrected by a racing save.
   */
  public Optional<StreamSession> removeSession(UUID sessionId) {
    return retire(sessionId, () -> runtimeRegistry.removeById(sessionId));
  }

  /** {@link #removeSession}, but only of this start: a later one with its identifier stays. */
  Optional<StreamSession> removeSession(@NonNull StreamSessionRegistration registration) {
    var id = registration.streamSessionId();
    return retire(
        id, () -> runtimeRegistry.find(registration).flatMap(_ -> runtimeRegistry.removeById(id)));
  }

  /** {@link #removeSession}, but only when no request reached the session since the cutoff. */
  Optional<StreamSession> removeSessionIfLastAccessedBefore(UUID sessionId, Instant cutoff) {
    return retire(sessionId, () -> runtimeRegistry.removeIfLastAccessedBefore(sessionId, cutoff));
  }

  private Optional<StreamSession> retire(UUID id, Supplier<Optional<StreamSession>> removal) {
    return withSessionLock(
        id,
        () -> {
          var removed = removal.get();
          removed
              .map(StreamSession::getRegistration)
              .ifPresent(registration -> {
                dropCandidate(registration);
                registrationByHeldIdentifier.put(id, registration);
              });
          return removed;
        });
  }

  /**
   * Stops every producer of a session already removed from the registry. Taking the mutex closes
   * the window where a concurrent replace could start a producer for a destroyed session.
   */
  public void stopForDestroy(@NonNull StreamSessionRegistration registration) {
    var sessionId = registration.streamSessionId();
    withSessionLock(
        sessionId,
        () -> {
          try {
            dispatch.getExecutor().destroySession(registration);
          } finally {
            // Seek state belongs to the stopped attempts. Delivery cleanup can outlive this
            // registration.
            seekPriority.forgetSession(sessionId);
          }
        });
  }

  /**
   * Settles a stream copy's completed job attempt (ADR 0052). Completion comes only after the
   * server accepted the last segment, so stored segments ending short of the playlist's last show a
   * short copy. A source-ended-early report caps later starts.
   */
  public Optional<ShortCopy> settleCompletedJobAttempt(@NonNull CompletedJobAttempt completion) {
    var registration = completion.registration();
    return withSessionVariants(
        registration,
        lookup ->
            runtimeRegistry
                .find(registration)
                .flatMap(session -> settle(session, completion, lookup)));
  }

  private Optional<ShortCopy> settle(
      StreamSession session, CompletedJobAttempt completion, SessionVariantsLookup lookup) {
    completion
        .sourceEndedEarly()
        .ifPresent(
            report -> session.markLastSegmentWithSourceMedia(report.lastSegmentWithSourceMedia()));
    var variant = media.of(session, completion.variantLabel());
    return lookup.find().flatMap(owner -> owner.lifecycle(variant).completed(variant, completion));
  }

  /**
   * Whether the segment lies past the stream session's normal end: past its short copy, or in a
   * stream session that has already ended normally because it resumes at or beyond its media end.
   */
  public boolean liesPastTheNormalEnd(
      @NonNull StreamSessionRegistration registration, @NonNull String segmentName) {
    return runtimeRegistry
        .find(registration)
        .flatMap(session -> RecoveryResult.answerPastTheEnd(session, segmentName))
        .filter(RecoveryResult.PAST_THE_NORMAL_END::equals)
        .isPresent();
  }

  /**
   * The media time the requested variant's stored segments cover without a gap around the position;
   * the requested variant is the newest media-segment request's, else the first listed. Empty for
   * direct play and when the segment holding the position is not stored.
   */
  public Optional<MediaTimeRange> producedRangeAround(
      @NonNull StreamSession session, @NonNull Duration position) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Optional.empty();
    }

    return media.of(session, requestedVariant(session)).producedRangeAround(position);
  }

  private String requestedVariant(StreamSession session) {
    return selection(session.getRegistration())
        .map(VariantSwitchState::requestedLabel)
        .orElseGet(() -> VariantMedia.firstListed(session));
  }

  /**
   * Whether the playlists of this start can list the segment. A start that ended advertises
   * nothing, so a request that asks after the end reads nothing that a later start stored.
   */
  public boolean advertises(
      @NonNull StreamSessionRegistration registration, @NonNull String segmentName) {
    return runtimeRegistry
        .find(registration)
        .filter(session -> !media.unadvertised(session, segmentName))
        .isPresent();
  }

  private void withSessionLock(UUID sessionId, Runnable action) {
    withSessionLock(
        sessionId,
        () -> {
          action.run();
          return null;
        });
  }

  // Two threads that each hold one stream session's mutex and wait for the other's wait forever.
  private <T> T withSessionLock(UUID sessionId, Supplier<T> action) {
    var lock = sessionMutex.getMutex(sessionId);
    if (!lock.isHeldByCurrentThread() && sessionMutex.isAnyMutexHeldByCurrentThread()) {
      throw new IllegalStateException(
          "Another stream session's mutex is held while taking the mutex of stream session "
              + sessionId);
    }

    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }
}
