package com.streamarr.server.services.streaming.streamsession;

import com.google.common.base.Throwables;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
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
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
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
      @NonNull SessionMedia.Chooser sessionMedia) {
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
        command,
        () ->
            sessionFor(command, mediaFile, media)
                .startingSubtitleRendition(media.startingSubtitleRendition()));
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> carryOut(
      StartDecision decision,
      CreateStreamSessionCommand command,
      Supplier<StreamSession.StreamSessionBuilder> newSession) {
    return switch (decision) {
      case StartDecision.DirectPlay plan -> startDirectPlay(newSession.get(), plan);
      case StartDecision.Hls plan ->
          startHls(
              hlsSessionOf(newSession.get(), plan), this::startTheTopVariantThatTheBudgetKeeps);
      case StartDecision.LoneAutoCopy lone -> startLoneAutoCopy(lone, newSession);
      case StartDecision.Refused(var rejection) -> Outcome.rejected(rejection);
      case StartDecision.NeedsRoom(var busy, var askAgain) ->
          carryOut(
              askAgain.apply(stopALeftVariantFor(busy, command.registration().streamSessionId())),
              command,
              newSession);
    };
  }

  private StartDecision.StopResult stopALeftVariantFor(TranscodeDecision decision, UUID sessionId) {
    return producerLifecycle.stopLeftVariantOfAnotherStreamSession(sessionId, decision)
        ? StartDecision.StopResult.STOPPED
        : StartDecision.StopResult.NOTHING_STOPPED;
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startLoneAutoCopy(
      StartDecision.LoneAutoCopy lone, Supplier<StreamSession.StreamSessionBuilder> newSession) {
    Function<UploadBudgetCause, Optional<StreamSession>> encodeInItsPlace =
        exceeded ->
            lone.encodeInItsPlace()
                .get()
                .map(encode ->
                    hlsSessionOf(
                        newSession.get().uploadBudgetCause(Optional.of(exceeded)), encode));
    return startHls(
        hlsSessionOf(newSession.get(), lone.copy()),
        copy -> startWithinTheBudget(copy, encodeInItsPlace));
  }

  private static StreamSession hlsSessionOf(
      StreamSession.StreamSessionBuilder builder, StartDecision.Hls plan) {
    return builder
        .mediaProbe(plan.source())
        .fixedMediaEnd(plan.fixedMediaEnd())
        .transcodeDecision(plan.transcodeDecision())
        .variants(plan.variants())
        .variantEncoders(plan.variantEncoders())
        .build();
  }

  // The first start runs once the stream session is registered. It answers the stream session that
  // plays.
  private Outcome<StreamSession, CreateStreamSessionRejection> startHls(
      StreamSession planned, UnaryOperator<StreamSession> firstStart) {
    if (planned.getNormalEnd().isPresent()) {
      producerLifecycle.register(planned);
      return Outcome.accepted(planned);
    }

    startAtTheStartSegment(planned);
    // A refused stream session ID must leave its earlier stream session's state and producers
    // alone.
    producerLifecycle.register(planned);
    var registration = planned.getRegistration();
    StreamSession started;
    try {
      started = firstStart.apply(planned);
    } catch (NoFreeJobSlotException _) {
      // Another start took the room after this decision, so nothing was dispatched.
      discardRefusedStartup(registration);
      return Outcome.rejected(startDecider.refuseWhenNoEligibleWorkerHasRoom());
    } catch (RuntimeException startupFailure) {
      rollbackFailedStartup(registration, startupFailure);
      throw startupFailure;
    }

    log.info(
        "Created streaming session {} for media file {} (mode: {}, variants: {})",
        started.getStreamSessionId(),
        started.getMediaFileId(),
        started.getTranscodeDecision().transcodeMode(),
        started.getVariants().size());
    return Outcome.accepted(started);
  }

  // When the upload budget leaves out the first-listed variant, the top variant that it keeps holds
  // the job slot until the player reads its playlist. The budget never refuses playback, so the
  // first-listed variant starts when no worker starts that one: a copy needs no encoder (ADR 0104).
  private StreamSession startTheTopVariantThatTheBudgetKeeps(StreamSession session) {
    var topKept = uploadBudget.topKeptVariant(session);
    var firstListed = VariantMedia.firstListed(session);
    try {
      return producerLifecycle.startListedVariant(session, topKept);
    } catch (TranscodeException refused) {
      if (topKept.equals(firstListed)) {
        throw refused;
      }

      log.info(
          "No worker started variant {} of session {}, so variant {} starts: {}",
          topKept,
          session.getStreamSessionId(),
          firstListed,
          refused.getMessage());
      return producerLifecycle.startListedVariant(session, firstListed);
    }
  }

  // Two copies that start at once each count the other. The copy plays over the budget when no
  // encode can start or counts less (ADR 0104). An encode's stream URL names each variant, so it
  // is longer than the copy's.
  private StreamSession startWithinTheBudget(
      StreamSession copy, Function<UploadBudgetCause, Optional<StreamSession>> encodeInItsPlace) {
    return uploadBudget
        .exceededBy(copy)
        .flatMap(encodeInItsPlace)
        .filter(encode -> uploadBudget.countsLess(encode, copy))
        .filter(streamUrlLimit::admits)
        .filter(this::tryStartInPlaceOfItsCopy)
        .orElseGet(() -> startTheTopVariantThatTheBudgetKeeps(copy));
  }

  private boolean tryStartInPlaceOfItsCopy(StreamSession encode) {
    startAtTheStartSegment(encode);
    return producerLifecycle.tryStartInPlaceOfItsCopy(encode, uploadBudget.topKeptVariant(encode));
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
