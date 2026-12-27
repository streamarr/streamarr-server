package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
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
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Owns every producer mutation of a stream session. One session mutex for each start serializes
 * them, its startup included, until the start leaves the registry. A thread holds at most one
 * session mutex.
 */
@Slf4j
public class ProducerLifecycleService {

  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<StreamSessionRegistration> sessionMutex;
  private final ApplicationEventPublisher eventPublisher;
  private final UnservedSegments unservedSegments;
  private final Clock clock;
  private final ViewerStatusPublisher viewerStatusPublisher;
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
      @NonNull UnservedSegments unservedSegments,
      Clock clock) {
    this.runtimeRegistry = runtimeRegistry;
    this.sessionMutex = sessionMutex;
    this.eventPublisher = eventPublisher;
    this.unservedSegments = unservedSegments;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.media = new VariantMedia.Source(segmentStore, properties);
    this.timeBetweenAccesses = properties.sessionTimeout().dividedBy(2);
    var requests = new VariantJobRequests(properties);
    this.viewerStatusPublisher =
        ViewerStatusPublisher.builder()
            .jobAttemptControl(jobAttemptControl)
            .runtimeRegistry(runtimeRegistry)
            .clock(this.clock)
            .selection(this::selection)
            .build();
    this.dispatch =
        VariantDispatcher.builder()
            .connectedWorkers(connectedWorkers)
            .jobAttemptControl(jobAttemptControl)
            .registry(runtimeRegistry)
            .requests(requests)
            .viewerStatusPublisher(viewerStatusPublisher)
            .build();
  }

  @FunctionalInterface
  private interface SessionVariantsLookup {
    Optional<SessionVariants> find();
  }

  private <T> T withSessionVariants(
      StreamSessionRegistration registration, Function<SessionVariantsLookup, T> action) {
    return withSessionLock(registration, () -> action.apply(variantsOf(registration)));
  }

  // A worker reports on one thread. This tells no worker what the report changed, because a slow
  // connection would hold up the next report: ViewerStatusListener does that.
  private <T> T withSessionVariantsForAReport(
      StreamSessionRegistration registration, Function<SessionVariantsLookup, T> action) {
    return withSessionLock(registration, () -> action.apply(variantsOf(registration)), _ -> {});
  }

  // The only way to create an owner. Every registry removal holds the same session mutex, so the
  // lookup creates an owner only while the registry holds its stream session.
  private SessionVariantsLookup variantsOf(StreamSessionRegistration registration) {
    return () ->
        runtimeRegistry
            .find(registration)
            .map(_ ->
                sessions.computeIfAbsent(registration, _ -> new SessionVariants(dispatch, clock)));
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

  private boolean alreadyPlays(SegmentRequest delivered) {
    return switchesOf(delivered.registration())
        .filter(switches -> switches.alreadyPlays(delivered))
        .isPresent();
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
    return withSessionVariants(request.registration(), lookup -> doRecover(request, lookup));
  }

  // The stream session can have changed the variant that it requests while the request waited for
  // the session mutex.
  private Recovery doRecover(SegmentRequest prepared, SessionVariantsLookup lookup) {
    var request = resolvedToRequestedVariant(prepared);
    var registration = request.registration();
    var session = runtimeRegistry.find(registration).orElse(null);
    if (session == null) {
      return new Recovery(RecoveryResult.SESSION_GONE, request);
    }

    // A held request keeps the producer it waits for from going idle.
    runtimeRegistry.touch(registration, clock.instant());
    if (!session.offersVariant(request.variantLabel())) {
      return new Recovery(RecoveryResult.SESSION_GONE, request);
    }

    var variant = media.of(session, request.variantLabel());
    var result =
        lookup
            .find()
            .map(owner -> owner.recover(variant, request))
            .orElse(RecoveryResult.SESSION_GONE);
    return new Recovery(result, request);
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
    withCurrentAttempt(
        new ReportedAttempt(registration, variantLabel, attemptId), VariantLifecycle::progress);
  }

  /**
   * Ends the variant's wait for room when a worker reports that it started the current job attempt
   * (ADR 0089). The report counts even if the job attempt ends before a request looks again.
   */
  void confirmStart(
      @NonNull StreamSessionRegistration registration,
      @NonNull String variantLabel,
      @NonNull UUID attemptId) {
    withCurrentAttempt(
        new ReportedAttempt(registration, variantLabel, attemptId),
        (variant, _) -> variant.startConfirmed());
  }

  private record ReportedAttempt(
      StreamSessionRegistration registration, String variantLabel, UUID attemptId) {}

  // Does nothing once another job attempt has replaced the reported one.
  private void withCurrentAttempt(
      ReportedAttempt reported, BiConsumer<VariantLifecycle, TranscodeHandle> action) {
    withSessionVariantsForAReport(
        reported.registration(),
        lookup -> {
          runWithCurrentAttempt(reported, lookup, action);
          return null;
        });
  }

  private void runWithCurrentAttempt(
      ReportedAttempt reported,
      SessionVariantsLookup lookup,
      BiConsumer<VariantLifecycle, TranscodeHandle> action) {
    var variant =
        runtimeRegistry
            .find(reported.registration())
            .map(current -> media.of(current, reported.variantLabel()))
            .orElse(null);
    if (variant == null) {
      return;
    }

    var current = variant.current(reported.attemptId());
    if (current.isEmpty()) {
      return;
    }

    lookup.find().ifPresent(owner -> action.accept(owner.lifecycle(variant), current.get()));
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
    return admit(session, runtimeRegistry::register);
  }

  /**
   * Gives a registered start another plan, once the plan before it is cleaned up. Refuses it after
   * that start has ended, also while a later start of the stream session is registered.
   */
  boolean tryReplace(@NonNull StreamSession session) {
    return admit(session, runtimeRegistry::replace);
  }

  private boolean admit(StreamSession session, Predicate<StreamSession> registry) {
    return withSessionLock(
        session.getRegistration(),
        () -> {
          if (!registry.test(session)) {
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
    var started =
        withSessionVariants(
            registration,
            lookup -> {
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

  /** Whether a worker that can run the first start makes room itself. */
  boolean canAskForRoom(StreamSession session, String variantLabel) {
    var variant = media.of(session, variantLabel);
    return !dispatch.workersThatMakeRoom(dispatch.targets(variant)).isEmpty();
  }

  /**
   * The first start of a new stream session as a request, which {@link #lookForRoom} repeats while
   * it waits. It asks for room as the player's first initialization request does (ADR 0089).
   */
  SegmentRequest firstStartOf(StreamSession session, String variantLabel) {
    return SegmentRequest.builder()
        .registration(session.getRegistration())
        .variantLabel(variantLabel)
        .segmentName(SegmentNames.INITIALIZATION_SEGMENT_NAME)
        .arrival(requestArrivals.incrementAndGet())
        .build();
  }

  /** Asks full workers one after the other to make room for the first start (ADR 0089). */
  RoomForFirstStart lookForRoom(SegmentRequest firstStart) {
    var looked = recoverResolved(firstStart).result();
    return askVariantOf(
        firstStart, (lifecycle, variant) -> lifecycle.roomForFirstStart(variant, looked));
  }

  /**
   * Whether a worker has confirmed the first start. Asks no worker, unlike {@link #lookForRoom}.
   */
  boolean hasFoundRoom(SegmentRequest firstStart) {
    return askVariantOf(firstStart, VariantLifecycle::hasFoundRoom);
  }

  private <T> T askVariantOf(
      SegmentRequest firstStart, BiFunction<VariantLifecycle, VariantMedia, T> question) {
    return withSessionVariants(
        firstStart.registration(),
        lookup ->
            offered(firstStart)
                .flatMap(variant ->
                    lookup.find().map(owner -> question.apply(owner.lifecycle(variant), variant)))
                .orElseThrow(() ->
                    new SessionNotFoundException(firstStart.registration().streamSessionId())));
  }

  /** How long a start waits for room, counted from its first refusal (ADR 0089). */
  Duration longestWaitForRoom() {
    return media.untrackedTimeout();
  }

  /**
   * Starts a listed variant of the encode in place of its registered copy, which started no job
   * attempt. It asks no full worker for room. Answers whether a worker took the job; otherwise the
   * copy stays registered (ADR 0104).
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
            .filter(_ -> runtimeRegistry.replace(encode.session()))
            .orElseThrow(() -> new SessionNotFoundException(encode.id()));
    try {
      lookup.find().orElseThrow().startFirstInPlaceOfACopy(encode);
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
        && dispatch.hasRoomFor(media.of(session, variantLabel));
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
   * The playlist served now lists the first-listed variant. So the next media-segment request may
   * stop the variant that the server started for an earlier playlist. When that one has no running
   * job attempt, the first-listed variant is the one that may ask for room (ADR 0089).
   */
  void endPlaylistPlaceOnceUnused(StreamSessionRegistration registration) {
    if (switchesOf(registration).flatMap(VariantSwitches::startedForThePlaylist).isEmpty()) {
      return;
    }

    withSessionVariants(
        registration,
        lookup -> {
          runtimeRegistry
              .find(registration)
              .map(session -> media.of(session, VariantMedia.firstListed(session)))
              .ifPresent(firstListed ->
                  lookup.find().ifPresent(owner -> owner.endPlaylistPlaceOnceUnused(firstListed)));
          return null;
        });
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
    return withSessionVariants(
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
          startRequestedVariant(request, lookup);
          return request;
        });
  }

  private void startRequestedVariant(SegmentRequest request, SessionVariantsLookup lookup) {
    var played = playedVariant(request);
    SegmentNames.indexOf(request.segmentName())
        .ifPresent(index -> requestMedia(request, index, lookup));

    var refusal = tryStartVariantOnDemand(request, lookup);
    if (refusal.isPresent() && isNewest(request)) {
      played.ifPresent(variant -> keepSuspended(request.registration(), variant));
    }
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

    viewerStatusPublisher.mediaRequested(request, found.get().endOf(request.segmentName()));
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

  // Answers why the variant could not start, or nothing when it started or needed no start.
  private Optional<String> tryStartVariantOnDemand(
      SegmentRequest request, SessionVariantsLookup lookup) {
    var variant = offered(request);
    if (variant.isEmpty()) {
      return Optional.empty();
    }

    return lookup.find().flatMap(owner -> owner.startOnDemand(variant.get(), request));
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
          noteRequestedAudio(request);
          startTheFirstProducer(request, lookup);
          return request;
        });
  }

  // An initialization segment holds no media.
  private void noteRequestedAudio(SegmentRequest request) {
    if (SegmentNames.indexOf(request.segmentName()).isEmpty()) {
      return;
    }

    offered(request)
        .ifPresent(variant ->
            viewerStatusPublisher.mediaRequested(request, variant.endOf(request.segmentName())));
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
   * Ends the seek that the request started. Called once for each segment request when it ends, with
   * its segment, without it or with a failure.
   */
  public void segmentRequestEnded(@NonNull SegmentRequest ended) {
    viewerStatusPublisher.requestEnded(ended);
    viewerStatusPublisher.sendUpdates(ended.registration());
  }

  /** The player reported its position, which {@link #sendViewerStatus} passes on. */
  void viewerReported(@NonNull StreamSessionRegistration registration) {
    viewerStatusPublisher.viewerReported(registration);
  }

  /** Tells the workers what they do not know yet about the stream session's viewer. */
  void sendViewerStatus(@NonNull StreamSessionRegistration registration) {
    viewerStatusPublisher.sendUpdates(registration);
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
    if (SegmentNames.indexOf(delivered.segmentName()).isEmpty() || alreadyPlays(delivered)) {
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
    }

    session.suspend();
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
    return withSessionLock(registration, () -> runtimeRegistry.remove(registration));
  }

  /**
   * {@link #removeSession}, but only when no request reached the session since the cutoff. Its
   * playback session closes under the same mutex.
   */
  Optional<StreamSession> removeSessionIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
    return withSessionLock(
        registration,
        () ->
            close.inOneStepWith(
                () -> runtimeRegistry.removeIfLastAccessedBefore(registration, cutoff)));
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
      viewerStatusPublisher.forget(registration);
    }
  }

  /**
   * Settles a stream copy's completed job attempt (ADR 0052). Completion comes only after the
   * server accepted the last segment, so stored segments ending short of the playlist's last show a
   * short copy. A source-ended-early report caps later starts.
   */
  public Optional<ShortCopy> settleCompletedJobAttempt(@NonNull CompletedJobAttempt completion) {
    var registration = completion.registration();
    return withSessionVariantsForAReport(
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
    return withSessionLock(
        registration, action, released -> sendViewerStatusOnceReleased(registration, released));
  }

  private <T> T withSessionLock(
      StreamSessionRegistration registration,
      Supplier<T> action,
      Consumer<ReentrantLock> afterRelease) {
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

      afterRelease.accept(lock);
    }
  }

  // Everything that starts a job attempt or changes its purpose holds the session mutex. A thread
  // that took the mutex again tells the workers when it releases the mutex for the last time.
  private void sendViewerStatusOnceReleased(
      StreamSessionRegistration registration, ReentrantLock released) {
    if (!released.isHeldByCurrentThread()) {
      viewerStatusPublisher.sendUpdates(registration);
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
