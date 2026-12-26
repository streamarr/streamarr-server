package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.events.library.UnmeasuredCopyStartedEvent;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.PlaybackLock;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Owns every producer mutation of a stream session. One session mutex for each start serializes
 * them, its startup included, until the start leaves the registry. A thread holds at most one
 * session mutex: it releases its own before taking a free one to stop a left variant.
 */
@Slf4j
public class ProducerLifecycleService {

  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<StreamSessionRegistration> sessionMutex;
  private final ApplicationEventPublisher eventPublisher;
  private final JobAttemptPauser jobAttemptPauser;
  private final UnservedSegments unservedSegments;
  private final Clock clock;
  private final VariantDispatcher dispatch;
  private final VariantMedia.Source media;
  private final Duration timeBetweenAccesses;
  private final AtomicLong requestArrivals = new AtomicLong();
  private final ConcurrentHashMap<StreamSessionRegistration, SessionVariants> sessions =
      new ConcurrentHashMap<>();

  @Builder
  private ProducerLifecycleService(
      ConnectedWorkers connectedWorkers,
      JobAttemptControl jobAttemptControl,
      SegmentStore segmentStore,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      MutexFactory<StreamSessionRegistration> sessionMutex,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull JobAttemptPauser jobAttemptPauser,
      @NonNull UnservedSegments unservedSegments,
      Clock clock) {
    this.runtimeRegistry = runtimeRegistry;
    this.sessionMutex = sessionMutex;
    this.eventPublisher = eventPublisher;
    this.jobAttemptPauser = jobAttemptPauser;
    this.unservedSegments = unservedSegments;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.media = new VariantMedia.Source(segmentStore, properties, jobAttemptPauser);
    this.timeBetweenAccesses = properties.sessionTimeout().dividedBy(2);
    var requests = new VariantJobRequests(properties);
    this.dispatch =
        VariantDispatcher.builder()
            .connectedWorkers(connectedWorkers)
            .jobAttemptControl(jobAttemptControl)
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
        registration,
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

  // Also for readers without the session mutex, which ask for the last requested variant until the
  // delivery cleanup has run. The record therefore stays until then.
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

  private void stopKeepingLeftVariant(StreamSessionRegistration registration) {
    switchesOf(registration).ifPresent(VariantSwitches::stopKeepingLeftVariant);
  }

  /**
   * A recovery answer with the request recovery examined under the session mutex, which an audio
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
            // Under the session mutex that settles the reclaim, so no request waits on its ended
            // claim.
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
        case VariantLifecycle.NeedsRoom _, VariantLifecycle.NeedsPlaylistPlace _ ->
            throw new IllegalStateException("A recovery pass that needs room has no answer");
      };
    }
  }

  // Resolve the stream and its current audio writer again after releasing the session mutex.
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
  // step under the session mutex of this stream session, which learns whether a left variant
  // stopped. A stream session that ended since the look at the job slots needs no room.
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
        registration,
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

  void register(@NonNull StreamSession session) {
    if (!tryRegister(session)) {
      throw new IllegalStateException(
          "Stream session " + session.getStreamSessionId() + " is still registered");
    }
  }

  // Refuses a stream session ID while a start of it is registered. The cleanup of an ended start
  // keeps nobody waiting: it takes that start's session mutex, and changes only what that start
  // has.
  boolean tryRegister(@NonNull StreamSession session) {
    return withSessionLock(
        session.getRegistration(),
        () -> {
          if (!runtimeRegistry.register(session)) {
            return false;
          }

          createEntriesOf(session);
          return true;
        });
  }

  // Only here, under the session mutex that the end of the stream session takes too, so an entry
  // never comes after its only removal.
  private void createEntriesOf(StreamSession started) {
    if (started.getDelivery() != StreamDelivery.HLS) {
      return;
    }

    media.store().acceptSegmentsOf(started.getRegistration());
    unservedSegments.streamSessionStarts(started.getRegistration());
  }

  public void forgetRecovery(@NonNull StreamSessionRegistration registration) {
    withSessionLock(registration, () -> sessions.remove(registration));
  }

  /**
   * Starts a variant that the multivariant playlist lists, at the session's current segment (ADR
   * 0089). One other than the first-listed variant holds the playlist's place (ADR 0104).
   */
  public StreamSession startListedVariant(StreamSession session, String variantLabel) {
    var registration = session.getRegistration();
    var sessionId = registration.streamSessionId();
    var shortage = dispatch.shortage(VariantDispatcher.requirements(session, variantLabel));
    var started =
        withSessionVariantsAfterReclaim(
            registration,
            shortage,
            (_, lookup) -> {
              var current =
                  runtimeRegistry
                      .find(registration)
                      .orElseThrow(() -> new SessionNotFoundException(sessionId));
              var variant = media.of(current, variantLabel);
              lookup
                  .find()
                  .orElseThrow(() -> new SessionNotFoundException(sessionId))
                  .startFirst(variant);
              return current;
            });
    publishUnmeasuredCopyStart(started, variantLabel);
    return started;
  }

  /**
   * Starts a listed variant of the encode in place of its registered copy, which started no job
   * attempt. It stops no other stream session's left variant. Answers whether a worker took the
   * job; otherwise the copy stays registered (ADR 0104).
   */
  boolean tryStartInPlaceOfItsCopy(StreamSession encode, String variantLabel) {
    return withSessionVariants(
        encode.getRegistration(),
        lookup -> doStartInPlaceOfItsCopy(media.of(encode, variantLabel), lookup));
  }

  private boolean doStartInPlaceOfItsCopy(VariantMedia encode, SessionVariantsLookup lookup) {
    var copy =
        runtimeRegistry
            .find(encode.registration())
            .orElseThrow(() -> new SessionNotFoundException(encode.id()));
    runtimeRegistry.replace(encode.session());
    try {
      lookup.find().orElseThrow().startFirst(encode);
      return true;
    } catch (TranscodeException refusal) {
      log.info(
          "No worker started variant {} of session {} in place of its copy: {}",
          encode.label(),
          encode.id(),
          refusal.getMessage());
      runtimeRegistry.replace(copy);
      return false;
    }
  }

  /**
   * Starts the first of the variants that a served multivariant playlist lists, unless a listed one
   * runs, so that it holds a job slot before the player requests it (ADR 0104). Answers whether a
   * listed variant runs afterward.
   */
  boolean startTopListedVariantUnlessOneRuns(StreamSession session, List<String> listedVariants) {
    var registration = session.getRegistration();
    return withSessionVariants(
        registration,
        lookup ->
            runtimeRegistry
                .find(registration)
                .flatMap(current -> {
                  var listed =
                      listedVariants.stream().map(label -> media.of(current, label)).toList();
                  return lookup
                      .find()
                      .map(owner -> owner.startTopListedUnlessOneRuns(current, listed));
                })
                .orElse(false));
  }

  /**
   * Whether the variant can serve its player without waiting for room: its job attempt runs or has
   * stored its last segment, or a worker job slot is free for its start. No variant starts after
   * its hardware encoder failed.
   */
  boolean isPlayable(StreamSession session, String variantLabel) {
    var registration = session.getRegistration();
    if (runsOrHasCompleted(registration, variantLabel)) {
      return true;
    }

    return !dispatch.getJobAttemptControl().hasHardwareEncoderFailed(registration, variantLabel)
        && !dispatch.shortage(VariantDispatcher.requirements(session, variantLabel)).any();
  }

  private boolean runsOrHasCompleted(StreamSessionRegistration registration, String variantLabel) {
    return withSessionVariants(
        registration,
        lookup ->
            runtimeRegistry
                .find(registration)
                .map(current -> media.of(current, variantLabel))
                .flatMap(variant -> lookup.find().map(owner -> owner.runsOrHasCompleted(variant)))
                .orElse(false));
  }

  /**
   * Lets the next media-segment request stop the variant that an earlier playlist started, because
   * the playlist served now lists the first-listed variant and needs no other one (ADR 0089).
   */
  void endPlaylistPlaceWithTheNextMediaRequest(StreamSessionRegistration registration) {
    if (switchesOf(registration).flatMap(VariantSwitches::playlistPlaceHolder).isEmpty()) {
      return;
    }

    runWithSessionVariants(
        registration,
        lookup ->
            lookup.find().ifPresent(SessionVariants::endPlaylistPlaceWithTheNextMediaRequest));
  }

  // Published after the copy's job attempt is dispatched and outside the session mutex. A worker
  // accepts no bitrate scan chunk from the start of a job attempt, so no chunk of the scan that
  // the library then moves forward starts on the job attempt's worker (ADR 0054).
  private void publishUnmeasuredCopyStart(StreamSession session, String variantLabel) {
    if (!session.decisionOf(variantLabel).transcodeMode().copiesVideo()
        || session.getMediaProbe().streamMeasurements().isPresent()) {
      return;
    }

    eventPublisher.publishEvent(new UnmeasuredCopyStartedEvent(session.getMediaFileId()));
  }

  /**
   * Applies the on-demand rules of ADR 0089 to one segment request under the session mutex; only
   * the newest media-segment request makes room. Returns the request numbered in order of arrival,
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
              offered(request)
                  .map(VariantMedia::session)
                  .ifPresent(StreamSession::stopWaitingForItsPlayer);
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
    runtimeRegistry
        .find(registration)
        .map(session -> session.runningJobAttempt(played.label()))
        .ifPresent(owner -> owner.keepSuspended(played.handle()));
  }

  private void requestMedia(SegmentRequest request, int index, SessionVariantsLookup lookup) {
    var found = offered(request);
    if (found.isEmpty()) {
      return;
    }

    jobAttemptPauser.mediaSegmentRequested(request.registration(), index);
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
   * Numbers an audio rendition's segment request under the session mutex, as {@link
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
          runtimeRegistry.find(registration).ifPresent(StreamSession::stopWaitingForItsPlayer);
          var request =
              SegmentRequest.builder()
                  .registration(registration)
                  .variantLabel(variantForAudio(registration))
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
  // under the session mutex, so the resolution holds through the look (ADR 0043).
  private SegmentRequest resolvedToRequestedVariant(SegmentRequest request) {
    if (!request.isAudioRendition()) {
      return request;
    }

    return SegmentRequest.builder()
        .registration(request.registration())
        .variantLabel(variantForAudio(request.registration()))
        .segmentName(request.segmentName())
        .audioRenditionStreamIndex(request.audioRenditionStreamIndex())
        .arrival(request.arrival())
        .build();
  }

  // The default variant once the session is gone, so a stored rendition segment still serves and
  // recovery then answers SESSION_GONE.
  private String variantForAudio(StreamSessionRegistration registration) {
    return runtimeRegistry
        .find(registration)
        .map(this::startedOrRequestedVariant)
        .orElse(StreamSession.defaultVariant());
  }

  // Before the first media-segment request, the variant that the server started under the upload
  // budget. Otherwise the requested variant.
  private String startedOrRequestedVariant(StreamSession session) {
    return switchesOf(session.getRegistration())
        .flatMap(VariantSwitches::startedBeforeTheFirstMediaRequest)
        .orElseGet(() -> requestedVariant(session));
  }

  /**
   * Stops another stream session's left variant when no slot is free for a producer with this
   * decision, as a left variant never keeps a session from playing (ADR 0089). The caller holds
   * none of the four playback locks. Answers whether it stopped one.
   */
  boolean stopLeftVariantOfAnotherStreamSession(UUID sessionId, TranscodeDecision decision) {
    var shortage = dispatch.shortage(VariantRequirements.initial(decision));
    return stopLeftVariantOfAnotherStreamSession(new RoomSearch(sessionId, shortage, () -> true));
  }

  // Answers whether it stopped one. It takes another stream session's mutex only when that mutex is
  // free, so it never waits on another stream session's work. A caller that held its own mutex
  // would keep two stream sessions that look for room at once from taking each other's mutex.
  private boolean stopLeftVariantOfAnotherStreamSession(RoomSearch search) {
    PlaybackLock.STREAM_SESSION.requireMayTakeAnother();
    if (!search.shortage().any()) {
      return false;
    }

    for (var other : sessionsKeepingALeftVariant()) {
      if (!other.streamSessionId().equals(search.streamSessionId())
          && tryStopLeftVariant(other, search)) {
        return true;
      }
    }

    return false;
  }

  private List<StreamSessionRegistration> sessionsKeepingALeftVariant() {
    return sessions.entrySet().stream()
        .filter(session -> session.getValue().switches().isKeepingLeftVariant())
        .map(Map.Entry::getKey)
        .toList();
  }

  private boolean tryStopLeftVariant(StreamSessionRegistration registration, RoomSearch search) {
    var lock = sessionMutex.getMutex(registration);
    var holding = PlaybackLock.STREAM_SESSION.beforeTaking(lock);
    if (!lock.tryLock()) {
      return false;
    }

    try {
      return holding.call(() -> doStopLeftVariant(registration, search));
    } finally {
      lock.unlock();
    }
  }

  private boolean doStopLeftVariant(StreamSessionRegistration registration, RoomSearch search) {
    var session = runtimeRegistry.find(registration);
    var owner = sessions.get(registration);
    if (session.isEmpty() || owner == null) {
      stopKeepingLeftVariant(registration);
      return false;
    }

    var current = session.get();
    return owner.stopLeft(media.of(current, requestedVariant(current)), search);
  }

  /** The request waits for its segment, so no seek pauses the job attempt that produces it. */
  public void segmentRequestWaits(SegmentRequest waiting) {
    runtimeRegistry
        .find(waiting.registration())
        .ifPresent(
            session -> jobAttemptPauser.segmentRequestWaits(session, waiting.variantLabel()));
  }

  /**
   * Ends the seek that the request started. Called once for each segment request when it ends, with
   * its segment, without it or with a failure.
   */
  public void segmentRequestEnded(@NonNull SegmentRequest ended) {
    jobAttemptPauser.segmentRequestEnded(ended);
  }

  /**
   * The variant that the player plays, or that it waits for before its first segment. Empty when
   * the start ended, or before the player requests a media segment of a playlist whose first-listed
   * variant started.
   */
  public Optional<String> playedVariantOf(@NonNull StreamSessionRegistration registration) {
    return Optional.ofNullable(sessions.get(registration))
        .flatMap(session -> session.switches().played());
  }

  /** Whether an encoded lower variant runs beside the stream session's copy (ADR 0050). */
  public boolean runsALowerVariant(@NonNull StreamSessionRegistration registration) {
    var jobAttempts = dispatch.getJobAttemptControl();
    return runtimeRegistry.find(registration).stream()
        .flatMap(session ->
            session.getVariants().stream()
                .filter(
                    variant -> session.facts().lowerVariantEncodeOf(variant.label()).isPresent()))
        .anyMatch(variant -> jobAttempts.isRunning(registration, variant.label()));
  }

  /**
   * Whether the variant is the one that the player requests: the variant of the stream session's
   * newest media-segment request, or any variant before the player requests a media segment.
   */
  public boolean isRequestedVariant(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    return selection(registration)
        .map(state -> state.requestedLabel().equals(variantLabel))
        .orElse(true);
  }

  /**
   * Whether a video request for the request's variant may make room by stopping another stream
   * session's left variant (ADR 0089).
   */
  public boolean mayStopALeftVariantFor(@NonNull SegmentRequest request) {
    var workers =
        runtimeRegistry
            .find(request.registration())
            .map(session -> dispatch.targets(media.of(session, request.variantLabel())))
            .orElseGet(Set::of);
    return sessionsKeepingALeftVariant().stream()
        .filter(other -> !other.equals(request.registration()))
        .anyMatch(other -> mayFreeAJobSlotOnOneOf(workers, other));
  }

  private boolean mayFreeAJobSlotOnOneOf(
      Set<ExecutionTargetId> workers, StreamSessionRegistration registration) {
    return runtimeRegistry
        .find(registration)
        .map(session -> media.of(session, requestedVariant(session)))
        .filter(requested ->
            Optional.ofNullable(sessions.get(registration))
                .filter(owner -> owner.mayFreeAJobSlotOnOneOf(workers, requested))
                .isPresent())
        .isPresent();
  }

  /**
   * Whether the player can go on in another variant than the one that it requests here: a variant
   * of the stream session runs, or one has stored this segment.
   */
  public boolean servesInAnotherVariant(@NonNull SegmentRequest request) {
    var jobAttempts = dispatch.getJobAttemptControl();
    return runtimeRegistry.find(request.registration()).stream()
        .flatMap(session ->
            session.getVariants().stream().map(variant -> media.of(session, variant.label())))
        .anyMatch(variant ->
            jobAttempts.isRunning(variant.registration(), variant.label())
                || variant.storedSegmentOf(request));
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
        registration,
        () -> {
          var owner = sessions.get(registration);
          if (owner != null) {
            offered(delivered).ifPresent(variant -> owner.completeSwitch(variant, delivered));
          }
        });
  }

  /**
   * Suspends a start that no request reached since the cutoff, and answers whether it did. A
   * request that arrives after the check waits for the session mutex before it looks for a job
   * attempt, so it finds the session suspended and resumes it.
   */
  public boolean suspendIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration, @NonNull Instant cutoff) {
    return withSessionLock(registration, () -> doSuspend(registration, cutoff));
  }

  private boolean doSuspend(StreamSessionRegistration registration, Instant cutoff) {
    var session = runtimeRegistry.find(registration).orElse(null);
    if (session == null || !session.getLastAccessedAt().isBefore(cutoff)) {
      return false;
    }

    // A direct play has no job attempt. Asking the workers could hold its session mutex, and so its
    // player's next request, while another stream session waits for a worker's stream.
    if (session.getDelivery() == StreamDelivery.HLS) {
      dispatch.getJobAttemptControl().stop(registration);
      stopKeepingLeftVariant(registration);
    }

    session.suspend();
    session
        .getVariantHandles()
        .keySet()
        .forEach(label -> jobAttemptPauser.variantChanged(session, label));
    return true;
  }

  /**
   * Ends the suspension of a direct play whose player requested the source or reported that it
   * plays. It waits for the session mutex, so it also ends a suspension that has just begun. An HLS
   * stream session needs a segment request instead.
   */
  public void resumeDirectPlay(@NonNull StreamSessionRegistration registration) {
    runtimeRegistry
        .find(registration)
        .filter(session -> session.getDelivery() == StreamDelivery.DIRECT_PLAY)
        .ifPresent(
            directPlay -> withSessionLock(registration, directPlay::stopWaitingForItsPlayer));
  }

  /**
   * Removes the start from the registry under the session mutex and returns it, so an in-flight
   * replace either completes before the removal or observes it. Nothing puts an ended start back. A
   * later start stays.
   */
  public Optional<StreamSession> removeSession(@NonNull StreamSessionRegistration registration) {
    return removeFromRegistry(registration, () -> runtimeRegistry.remove(registration));
  }

  /**
   * {@link #removeSession}, but only when no request reached the session since the cutoff. Its
   * playback session closes under the same mutex.
   */
  Optional<StreamSession> removeSessionIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
    return removeFromRegistry(
        registration,
        () ->
            close.inOneStepWith(
                () -> runtimeRegistry.removeIfLastAccessedBefore(registration, cutoff)));
  }

  private Optional<StreamSession> removeFromRegistry(
      StreamSessionRegistration registration, Supplier<Optional<StreamSession>> removal) {
    return withSessionLock(
        registration,
        () -> {
          var removed = removal.get();
          if (removed.isPresent()) {
            stopKeepingLeftVariant(registration);
          }

          return removed;
        });
  }

  /**
   * Stops every producer of a start that {@link #removeSession} took out of the registry. The
   * removal held the session mutex, and under it no later action starts a producer of a start that
   * is gone. This takes no session mutex, because a stop can hang and nobody may wait for it.
   */
  void stopEndedStreamSession(@NonNull StreamSessionRegistration registration) {
    try {
      dispatch.getJobAttemptControl().stopAndForgetFailures(registration);
    } finally {
      // Seek state belongs to the stopped attempts. Delivery cleanup can outlive this
      // registration.
      jobAttemptPauser.forgetSession(registration);
    }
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
   * The media time that the stored segments of one variant cover without a gap around the position:
   * the requested variant, or before the first media-segment request the one that the upload budget
   * started. Empty for direct play and when the segment holding the position is not stored.
   */
  public Optional<MediaTimeRange> producedRangeAround(
      @NonNull StreamSession session, @NonNull Duration position) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Optional.empty();
    }

    return media.of(session, startedOrRequestedVariant(session)).producedRangeAround(position);
  }

  /**
   * The variant of the player's newest media-segment request, or the first-listed variant before
   * the player requests a media segment.
   */
  String requestedVariant(StreamSession session) {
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

  private void withSessionLock(StreamSessionRegistration registration, Runnable action) {
    withSessionLock(
        registration,
        () -> {
          action.run();
          return null;
        });
  }

  private <T> T withSessionLock(StreamSessionRegistration registration, Supplier<T> action) {
    var lock = sessionMutex.getMutex(registration);
    var holding = PlaybackLock.STREAM_SESSION.beforeTaking(lock);
    var suspension = new SuspensionWatch(registration);
    lock.lock();
    try {
      return holding.call(() -> suspension.during(action));
    } finally {
      lock.unlock();
      // A listener that runs under the mutex may take it again. Only the outer section publishes.
      if (!lock.isHeldByCurrentThread()) {
        suspension.publishAChange();
      }
    }
  }

  // Compares under the session mutex and publishes after it. A stream session that starts or ends
  // in between has no change here.
  @RequiredArgsConstructor
  private final class SuspensionWatch {

    private final StreamSessionRegistration registration;
    private boolean changed;

    private <T> T during(Supplier<T> action) {
      var before = waitsForItsPlayer();
      try {
        return action.get();
      } finally {
        var after = waitsForItsPlayer();
        changed = before.isPresent() && after.isPresent() && !before.equals(after);
      }
    }

    private Optional<Boolean> waitsForItsPlayer() {
      return runtimeRegistry.find(registration).map(StreamSession::waitsForItsPlayer);
    }

    // A listener that fails changes nothing for the caller, whose work is done.
    private void publishAChange() {
      if (!changed) {
        return;
      }

      try {
        eventPublisher.publishEvent(new StreamSessionSuspensionChangedEvent(registration));
      } catch (RuntimeException e) {
        log.warn("Could not announce that a stream session lost its player or got it back.", e);
      }
    }
  }
}
