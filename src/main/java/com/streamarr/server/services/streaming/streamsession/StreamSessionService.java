package com.streamarr.server.services.streaming.streamsession;

import com.google.common.base.Throwables;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.SessionDeliveryCleanup;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class StreamSessionService implements StreamingService {

  private final MediaFileRepository mediaFileRepository;
  private final SegmentStore segmentStore;
  private final PlaybackProbeService playbackProbeService;
  private final StreamingProperties properties;
  private final PlaybackAuthorityGate authorityGate;
  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final ProducerLifecycleService producerLifecycle;
  private final SessionDeliveryCleanup deliveryCoordinator;
  private final UnservedSegments unservedSegments;
  private final UploadBudget uploadBudget;
  private final StreamUrlLimit streamUrlLimit;
  private final SessionMedia.Chooser sessionMedia;
  private final StartDecider startDecider;
  private final VariantWakes variantWakes;
  private final Clock clock;

  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  private StreamSessionService(
      MediaFileRepository mediaFileRepository,
      ConnectedWorkers connectedWorkers,
      SegmentStore segmentStore,
      PlaybackProbeService playbackProbeService,
      TranscodeDecisionService transcodeDecisionService,
      QualityLadderService qualityLadderService,
      StreamingProperties properties,
      PlaybackAuthorityGate authorityGate,
      RuntimeStreamSessionRegistry runtimeRegistry,
      ProducerLifecycleService producerLifecycle,
      SessionDeliveryCleanup deliveryCoordinator,
      MeterRegistry meterRegistry,
      @NonNull ServerSettingsService serverSettings,
      @NonNull UnservedSegments unservedSegments,
      @NonNull UploadBudget uploadBudget,
      @NonNull StreamUrlLimit streamUrlLimit,
      @NonNull SessionMedia.Chooser sessionMedia,
      @NonNull VariantWakes variantWakes,
      Clock clock) {
    this.mediaFileRepository = mediaFileRepository;
    this.segmentStore = segmentStore;
    this.playbackProbeService = playbackProbeService;
    this.properties = properties;
    this.authorityGate = authorityGate;
    this.runtimeRegistry = runtimeRegistry;
    this.producerLifecycle = producerLifecycle;
    this.deliveryCoordinator = deliveryCoordinator;
    this.unservedSegments = unservedSegments;
    this.uploadBudget = uploadBudget;
    this.streamUrlLimit = streamUrlLimit;
    this.sessionMedia = sessionMedia;
    this.variantWakes = variantWakes;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.startDecider =
        StartDecider.builder()
            .connectedWorkers(connectedWorkers)
            .transcodeDecisionService(transcodeDecisionService)
            .qualityLadderService(qualityLadderService)
            .serverSettings(serverSettings)
            .properties(properties)
            .meterRegistry(meterRegistry)
            .build();
  }

  @Override
  public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
      CreateStreamSessionCommand command) {
    var identity = command.identity();
    if (identity.profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    authorityGate.requireAllowed(identity, identity.playbackAuthority());

    if (command.startPosition().filter(Duration::isNegative).isPresent()) {
      return Outcome.rejected(new CreateStreamSessionRejection.StartPositionOutOfRange());
    }

    var mediaFileId = command.mediaFileId();
    var mediaFile = mediaFileRepository.findById(mediaFileId);
    if (mediaFile.isEmpty()) {
      return Outcome.rejected(new CreateStreamSessionRejection.MediaFileNotFound(mediaFileId));
    }

    return playbackProbeService
        .read(mediaFileId)
        .fold(
            probe ->
                startSession(
                    command,
                    mediaFile.get(),
                    sessionMedia.chooseFor(command, mediaFile.get(), probe)),
            Outcome::rejected);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startSession(
      CreateStreamSessionCommand command, MediaFile mediaFile, SessionMedia media) {
    return carryOut(
        startDecider.decide(command, media),
        new NewStreamSession(
            () ->
                sessionFor(command, mediaFile, media)
                    .startingSubtitleRendition(media.startingSubtitleRendition()),
            new FirstStart(producerLifecycle, variantWakes, clock)));
  }

  // A decision can plan the stream session again, so each plan builds it anew.
  private record NewStreamSession(
      Supplier<StreamSession.StreamSessionBuilder> builder, FirstStart firstStart) {}

  private Outcome<StreamSession, CreateStreamSessionRejection> carryOut(
      StartDecision decision, NewStreamSession starting) {
    return switch (decision) {
      case StartDecision.DirectPlay plan -> startDirectPlay(starting.builder().get(), plan);
      case StartDecision.Hls plan -> startHls(starting, plan, budgetedStart(starting, plan));
      case StartDecision.LoneAutoCopy lone ->
          startHls(starting, lone.copy(), copy -> startWithinTheBudget(starting, lone, copy));
      case StartDecision.Refused(var rejection) -> Outcome.rejected(rejection);
    };
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startHls(
      NewStreamSession starting, StartDecision.Hls plan, UnaryOperator<StreamSession> firstStart) {
    var session = plannedSession(starting.builder().get(), plan);
    // A refused stream session ID must leave its earlier stream session's state and producers
    // alone.
    producerLifecycle.register(session);
    try {
      return startRegistered(starting, plan, session, firstStart);
    } catch (RuntimeException startupFailure) {
      rollbackFailedStartup(session.getRegistration(), startupFailure);
      throw startupFailure;
    }
  }

  // The first start answers the stream session that plays.
  private Outcome<StreamSession, CreateStreamSessionRejection> startRegistered(
      NewStreamSession starting,
      StartDecision.Hls plan,
      StreamSession session,
      UnaryOperator<StreamSession> firstStart) {
    if (session.getNormalEnd().isPresent()) {
      return Outcome.accepted(session);
    }

    try {
      var started = firstStart.apply(session);
      log.info(
          "Created streaming session {} for media file {} (mode: {}, variants: {})",
          started.getStreamSessionId(),
          started.getMediaFileId(),
          started.getTranscodeDecision().transcodeMode(),
          started.getVariants().size());
      return Outcome.accepted(started);
    } catch (NoFreeJobSlotException _) {
      return startWithTheNextPlan(starting, plan, session.getRegistration());
    }
  }

  private UnaryOperator<StreamSession> budgetedStart(
      NewStreamSession starting, StartDecision.Hls plan) {
    return session -> startTheTopVariantThatTheBudgetKeeps(starting, plan, session);
  }

  // When the upload budget leaves out the first-listed variant, the top variant that it keeps holds
  // the job slot until the player reads its playlist (ADR 0104).
  private StreamSession startTheTopVariantThatTheBudgetKeeps(
      NewStreamSession starting, StartDecision.Hls plan, StreamSession session) {
    var topKept = uploadBudget.topKeptVariant(session);
    var firstListed = VariantMedia.firstListed(session);
    if (topKept.equals(firstListed) || !plan.transcodeDecision().transcodeMode().copiesVideo()) {
      return plan.asksFullWorkers()
          ? starting.firstStart().start(session, topKept)
          : producerLifecycle.startListedVariant(session, topKept);
    }

    // The budget never refuses playback, and a copy needs no encoder. So the copy starts when no
    // worker starts its lower variant, which asks no full worker for room.
    try {
      return producerLifecycle.startListedVariant(session, topKept);
    } catch (TranscodeException refused) {
      log.info(
          "No worker started variant {} of session {}, so variant {} starts: {}",
          topKept,
          session.getStreamSessionId(),
          firstListed,
          refused.getMessage());
      return starting.firstStart().start(session, firstListed);
    }
  }

  // Two copies that start at once each count the other. The copy plays over the budget when no
  // encode can start or counts less (ADR 0104). An encode's stream URL names each variant, so it
  // is longer than the copy's.
  private StreamSession startWithinTheBudget(
      NewStreamSession starting, StartDecision.LoneAutoCopy lone, StreamSession copy) {
    return uploadBudget
        .exceededBy(copy)
        .flatMap(exceeded -> encodeInPlaceOf(lone, starting, exceeded))
        .filter(encode -> uploadBudget.countsLess(encode, copy))
        .filter(streamUrlLimit::admits)
        .filter(this::tryStartInPlaceOfItsCopy)
        .orElseGet(() -> startTheTopVariantThatTheBudgetKeeps(starting, lone.copy(), copy));
  }

  private Optional<StreamSession> encodeInPlaceOf(
      StartDecision.LoneAutoCopy lone, NewStreamSession starting, UploadBudgetCause exceeded) {
    return lone.encodeInItsPlace()
        .get()
        .map(encode ->
            plannedSession(
                starting.builder().get().uploadBudgetCause(Optional.of(exceeded)), encode));
  }

  private boolean tryStartInPlaceOfItsCopy(StreamSession encode) {
    return producerLifecycle.tryStartInPlaceOfItsCopy(encode, uploadBudget.topKeptVariant(encode));
  }

  // The start stays registered between its plans, so the viewer's close still finds it, and a
  // restart that takes its place stays.
  private Outcome<StreamSession, CreateStreamSessionRejection> startWithTheNextPlan(
      NewStreamSession starting,
      StartDecision.Hls refused,
      StreamSessionRegistration registration) {
    cleanUpRefusedPlan(registration);
    var next = refused.whenNoWorkerHasRoom().get();
    if (!(next instanceof StartDecision.Hls plan)) {
      discardRefusedStartup(registration);
      return carryOut(next, starting);
    }

    var session = plannedSession(starting.builder().get(), plan);
    return producerLifecycle.tryReplace(session)
        ? startRegistered(starting, plan, session, budgetedStart(starting, plan))
        : Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
  }

  private StreamSession plannedSession(
      StreamSession.StreamSessionBuilder builder, StartDecision.Hls plan) {
    var session =
        builder
            .mediaProbe(plan.source())
            .fixedMediaEnd(plan.fixedMediaEnd())
            .transcodeDecision(plan.transcodeDecision())
            .variants(plan.variants())
            .variantEncoders(plan.variantEncoders())
            .build();
    if (session.getNormalEnd().isEmpty()) {
      startAtTheStartSegment(session);
    }

    return session;
  }

  @Override
  public Optional<Duration> copiedAudioEnd(
      CreateStreamSessionCommand command,
      MediaProbe source,
      Optional<StreamInfo> selectedSubtitle) {
    return startDecider.copiedAudioEnd(command, source, selectedSubtitle);
  }

  @Override
  public boolean hasConnectedWorker() {
    return startDecider.hasConnectedWorker();
  }

  @Override
  public boolean startAgain(@NonNull StreamSession session) {
    var sessionId = session.getStreamSessionId();
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return startDirectPlayAgain(session);
    }

    if (session.getNormalEnd().isEmpty()) {
      startAtTheStartSegment(session);
    }

    if (!producerLifecycle.tryRegister(session)) {
      return false;
    }

    log.info("Started streaming session {} again from its signed decisions", sessionId);
    return true;
  }

  private boolean startDirectPlayAgain(StreamSession session) {
    if (!producerLifecycle.tryRegister(session)) {
      return false;
    }

    log.info("Started direct-play streaming session {} again", session.getStreamSessionId());
    return true;
  }

  // The first-listed variant's first job attempt starts at the segment that holds the start
  // position, on the stream session's own segment timeline.
  private void startAtTheStartSegment(StreamSession session) {
    var startPosition = session.getStartPosition();
    if (startPosition.isEmpty()) {
      return;
    }

    var timeline = MediaSegmentTimelines.of(session, properties);
    session.setCurrentSegment(timeline.mediaSegmentIndexAt(startPosition.get()));
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startDirectPlay(
      @NonNull StreamSession.StreamSessionBuilder builder, @NonNull StartDecision.DirectPlay plan) {
    var session =
        builder
            .delivery(StreamDelivery.DIRECT_PLAY)
            .mediaProbe(plan.source())
            .sourceContainer(plan.container())
            .directPlayAudioTrackPosition(plan.audioTrackPosition())
            .build();
    var refusal = startDecider.refuseDirectPlay(session);
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    producerLifecycle.register(session);
    log.info(
        "Created direct-play streaming session {} for media file {}",
        session.getStreamSessionId(),
        session.getMediaFileId());
    return Outcome.accepted(session);
  }

  private static StreamSession.StreamSessionBuilder sessionFor(
      CreateStreamSessionCommand command, MediaFile mediaFile, SessionMedia media) {
    return StreamSession.builder()
        .registration(command.registration())
        .playbackSessionId(command.playbackSessionId())
        .mediaFileId(command.mediaFileId())
        .authority(command.identity().playbackAuthority())
        .sourcePath(FilepathCodec.decode(mediaFile.getFilepathUri()))
        .subtitles(media.subtitles())
        .subtitleMode(media.subtitleMode())
        .subtitleModeAfterOff(media.subtitleModeAfterOff())
        .options(command.options())
        .startPosition(command.startPosition().orElse(null))
        .networkRoute(command.networkRoute())
        .uploadBudgetCause(command.uploadBudgetCause())
        .createdAt(Instant.now());
  }

  // Comes before the next decision, because the refused start can still hold a place on a worker.
  private void cleanUpRefusedPlan(StreamSessionRegistration registration) {
    var failures = new ArrayList<Throwable>();
    cleanUp(List.of(registration), unservedSegments::countAfterSessionStartFailed, failures);
    throwFailuresOrLog(List.of(), failures);
  }

  private void discardRefusedStartup(StreamSessionRegistration registration) {
    endEach(Set.of(registration), unservedSegments::countAfterSessionStartFailed);
  }

  private void rollbackFailedStartup(
      StreamSessionRegistration registration, RuntimeException startupFailure) {
    var failures = new ArrayList<Throwable>();
    cleanUp(
        takeOut(Set.of(registration), failures),
        unservedSegments::countAfterSessionStartFailed,
        failures);
    failures.forEach(startupFailure::addSuppressed);
  }

  @Override
  public StreamSessionAccess accessSession(PlaybackRequest request) {
    // The live check can wait on PostgreSQL past the session timeout, so the request counts first.
    var access =
        runtimeRegistry.access(
            request.streamSessionId(), session -> admits(session, request), Instant.now());
    if (!(access instanceof StreamSessionAccess.Granted(var session))) {
      return access;
    }

    return switch (authorityGate.decide(request.identity(), session.getAuthority())) {
      case ALLOWED -> access;
      case DENIED -> new StreamSessionAccess.Refused();
      case UNAVAILABLE -> throw new AuthorizationUnavailableException();
    };
  }

  private static boolean admits(StreamSession session, PlaybackRequest request) {
    var identity = request.identity();
    return request.deliveries().contains(session.getDelivery())
        && identity.profileId() != null
        && identity.playbackAuthority().equals(session.getAuthority());
  }

  @Override
  public Optional<String> playedVariantOf(StreamSessionRegistration registration) {
    return producerLifecycle.playedVariantOf(registration);
  }

  @Override
  public boolean runsALowerVariant(StreamSessionRegistration registration) {
    return producerLifecycle.runsALowerVariant(registration);
  }

  @Override
  public void endStreamSessions(@NonNull Collection<StreamSessionRegistration> registrations) {
    endEach(registrations, unservedSegments::countAfterSessionEnded);
  }

  private void endEach(
      Collection<StreamSessionRegistration> registrations,
      Consumer<StreamSessionRegistration> countUnservedSegments) {
    var failures = new ArrayList<Throwable>();
    var ended = takeOut(registrations, failures);
    cleanUp(ended, countUnservedSegments, failures);
    throwFailuresOrLog(ended, failures);
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull PlaybackSessionClose close) {
    var removed = producerLifecycle.removeSessionIfLastAccessedBefore(registration, cutoff, close);
    removed.ifPresent(
        session -> endAfterASweep(session, close, unservedSegments::countAfterSessionEnded));
    return removed.isPresent();
  }

  @Override
  public boolean evictSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull PlaybackSessionClose close) {
    var removed = producerLifecycle.removeSessionIfLastAccessedBefore(registration, cutoff, close);
    removed.ifPresent(session ->
        endAfterASweep(session, close, unservedSegments::countAfterDiskPressureEviction));
    return removed.isPresent();
  }

  private void endAfterASweep(
      StreamSession removed,
      PlaybackSessionClose close,
      Consumer<StreamSessionRegistration> countUnservedSegments) {
    var failures = new ArrayList<Throwable>();
    var ended = new ArrayList<>(List.of(removed.getRegistration()));
    wakeHeldRequests(removed.getRegistration(), failures);
    runCollectingFailure(failures, () -> close.afterTheRemovalOf(removed));
    ended.addAll(takeOut(close.othersToEnd(), failures));
    cleanUp(ended, countUnservedSegments, failures);
    throwFailuresOrLog(ended, failures);
  }

  // Comes before every cleanup, because each step of a cleanup can hang. Returns the starts that
  // this call removed.
  private List<StreamSessionRegistration> takeOut(
      Collection<StreamSessionRegistration> registrations, List<Throwable> failures) {
    var ended = new ArrayList<StreamSessionRegistration>();
    for (var registration : registrations) {
      runCollectingFailure(
          failures,
          () ->
              producerLifecycle
                  .removeSession(registration)
                  .ifPresent(_ -> {
                    ended.add(registration);
                    wakeHeldRequests(registration, failures);
                  }));
    }

    return ended;
  }

  // A held request can wait without a time limit.
  private void wakeHeldRequests(StreamSessionRegistration registration, List<Throwable> failures) {
    runCollectingFailure(failures, () -> deliveryCoordinator.wakeHeldRequests(registration));
  }

  // The starts are already unreachable, so every step runs even after an earlier one fails: a
  // failed stop must not orphan its segments. A deletion can hang, so every stop comes before it.
  private void cleanUp(
      List<StreamSessionRegistration> ended,
      Consumer<StreamSessionRegistration> countUnservedSegments,
      List<Throwable> failures) {
    for (var registration : ended) {
      runCollectingFailure(failures, () -> producerLifecycle.stopEndedStreamSession(registration));
    }

    for (var registration : ended) {
      runCollectingFailure(failures, () -> segmentStore.deleteSegmentsOf(registration));
      runCollectingFailure(failures, () -> countUnservedSegments.accept(registration));
      runCollectingFailure(failures, () -> deliveryCoordinator.forgetSession(registration));
    }
  }

  // The first failure leaves with the others suppressed.
  private static void throwFailuresOrLog(
      List<StreamSessionRegistration> ended, List<Throwable> failures) {
    if (failures.isEmpty()) {
      ended.forEach(registration ->
          log.info("Destroyed streaming session {}", registration.streamSessionId()));
      return;
    }

    var first = failures.getFirst();
    failures.stream().filter(later -> later != first).forEach(first::addSuppressed);
    Throwables.throwIfUnchecked(first);
  }

  // Also collects an Error, because no later sweep finds the stream sessions that it would leave.
  @SuppressWarnings("java:S1181")
  private static void runCollectingFailure(List<Throwable> failures, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException | Error failure) {
      failures.add(failure);
    }
  }

  @Override
  public Optional<StreamSession> findSession(UUID sessionId) {
    return runtimeRegistry.findById(sessionId);
  }

  @Override
  public Collection<StreamSession> getAllSessions() {
    return runtimeRegistry.findAll();
  }

  @Override
  public int getActiveSessionCount() {
    return runtimeRegistry.count();
  }
}
