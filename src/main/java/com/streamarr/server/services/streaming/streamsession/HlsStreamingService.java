package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.SessionDeliveryCleanup;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.decision.DirectPlayChoice;
import com.streamarr.server.services.streaming.decision.DirectPlayRequest;
import com.streamarr.server.services.streaming.decision.QualityLadder;
import com.streamarr.server.services.streaming.decision.QualityLadderRequest;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionRequest;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Builder
public class HlsStreamingService implements StreamingService {

  private static final String CAPACITY_REFUSALS_METRIC = "streamarr.streaming.capacity_refusals";
  private static final String MISSING_ENCODER_SESSIONS_METRIC =
      "streamarr.streaming.missing_encoder_sessions";

  private final MediaFileRepository mediaFileRepository;
  private final TranscodeExecutor transcodeExecutor;
  private final SegmentStore segmentStore;
  private final PlaybackProbeService playbackProbeService;
  private final TranscodeDecisionService transcodeDecisionService;
  private final QualityLadderService qualityLadderService;
  private final StreamingProperties properties;
  private final PlaybackAuthorityGate authorityGate;
  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final ProducerLifecycleService producerLifecycle;
  private final SessionDeliveryCleanup deliveryCoordinator;
  private final MeterRegistry meterRegistry;
  @NonNull private final ServerSettingsService serverSettings;
  @NonNull private final UnservedSegments unservedSegments;
  @NonNull private final SessionMedia.Chooser sessionMedia;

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

  // Only an HLS session ranks: direct play keeps the language rule's track (ADR 0045).
  private TranscodeDecisionRequest withRankedDefaultTrack(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request) {
    if (command.audioTrackPosition().isPresent() || request.chosenRendition().isPresent()) {
      return request;
    }

    return request.toBuilder()
        .source(transcodeDecisionService.withBestDefaultTrack(request))
        .build();
  }

  private static DirectPlayRequest directPlayRequestFor(
      @NonNull CreateStreamSessionCommand command, @NonNull SessionMedia media) {
    return DirectPlayRequest.builder()
        .source(media.probe())
        .capabilityDeclaration(command.capabilityDeclaration())
        .videoFormatConstraint(command.videoFormatConstraint())
        .viewerLimits(ViewerLimits.of(command.options()))
        .startsSubtitleRendition(media.startingSubtitleRendition().isPresent())
        .namesASubtitleTrack(
            command.subtitleTrackChoice() instanceof SubtitleTrackChoice.AtPosition)
        .selectedSubtitle(media.selectedSubtitle())
        .subtitleMode(media.subtitleMode())
        .build();
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startSession(
      CreateStreamSessionCommand command, MediaFile mediaFile, SessionMedia media) {
    var probe = media.probe();
    if (MediaSegmentTimelines.of(probe, properties).mediaSegmentCount() == 0) {
      return Outcome.rejected(new CreateStreamSessionRejection.NoMediaSegments());
    }

    var picture = probe.displayedSize();
    if (picture.width() <= 0 || picture.height() <= 0) {
      return Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize());
    }

    // Direct play uses no worker time, so it needs no connected worker (ADR 0045).
    var directPlayRequest = directPlayRequestFor(command, media);
    var directPlay = transcodeDecisionService.decideDirectPlay(directPlayRequest);
    if (directPlay instanceof DirectPlayChoice.Accepted(var container, var audioTrackPosition)) {
      return startDirectPlay(
          command,
          sessionFor(command, mediaFile, media)
              .delivery(StreamDelivery.DIRECT_PLAY)
              .mediaProbe(probe)
              .sourceContainer(container)
              .directPlayAudioTrackPosition(audioTrackPosition)
              .build());
    }

    // Without a connected worker no encoder is verified. That moment must not read as faulty
    // workers and admit a copy over the viewer's limits once a worker connects.
    var verifiedWorkers = transcodeExecutor.verifiedVideoCodecFamiliesByWorker();
    if (verifiedWorkers.isEmpty()) {
      return Outcome.rejected(refuseForLackOfCapacity(CapacityRefusal.NO_CONNECTED_WORKER));
    }

    var unranked =
        withWorkerSupport(
            command
                .decisionFor(probe, verifiedWorkers)
                .directPlayRefusals(directPlay.refusals())
                .selectedSubtitle(directPlayRequest.selectedSubtitle()));
    var request = withRankedDefaultTrack(command, unranked);
    var candidate =
        transcodeDecisionService
            .decide(request)
            .or(() -> finishedEncodeCandidate(command, request));
    if (candidate.isEmpty()) {
      candidate = decideAfterStoppingALeftVariant(command.streamSessionId(), request);
    }

    if (candidate.isEmpty()) {
      return Outcome.rejected(unavailableVideoFormat(request));
    }

    Outcome<Admission, CreateStreamSessionRejection> admitted =
        admission(request, candidate.orElseThrow())
            .fold(plan -> withCapacity(command, request, plan), Outcome::rejected);
    return admitted.fold(
        plan ->
            chooseVariantEncoders(command, request, plan)
                .map(encoders ->
                    startHls(
                        sessionFor(command, mediaFile, media)
                            .startingSubtitleRendition(media.startingSubtitleRendition())
                            .variantEncoders(encoders),
                        request,
                        plan))
                .orElseGet(() -> Outcome.rejected(unavailableVideoFormat(request))),
        Outcome::rejected);
  }

  private Outcome<Admission, CreateStreamSessionRejection> withCapacity(
      @NonNull CreateStreamSessionCommand command,
      @NonNull TranscodeDecisionRequest request,
      @NonNull Admission admission) {
    var sessionId = command.streamSessionId();
    var refusal =
        resumesPastMediaEnd(command, request, admission.decision())
            ? Optional.<CapacityRefusal>empty()
            : capacityRefusalFor(admission.decision());
    // A left variant only serves its own player's switch back, so it never keeps a new stream
    // session out (ADR 0019).
    if (refusal.isPresent() && isSlotShortage(refusal.get())) {
      producerLifecycle.stopLeftVariantOfAnotherStreamSession(sessionId, admission.decision());
      admission = admissionWithEncodersFreeNow(request).orElse(admission);
      refusal = capacityRefusalFor(admission.decision());
    }

    if (refusal.isPresent()) {
      return Outcome.rejected(refuseForLackOfCapacity(refusal.get()));
    }

    return Outcome.accepted(admission);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> startHls(
      @NonNull StreamSession.StreamSessionBuilder builder,
      @NonNull TranscodeDecisionRequest request,
      @NonNull Admission admission) {
    var decision = admission.decision();
    var variants = admission.variants();
    var session =
        builder
            .mediaProbe(request.source())
            .fixedMediaEnd(fixedMediaEndFor(request, decision))
            .transcodeDecision(decision)
            .variants(variants)
            .build();
    var sessionId = session.getSessionId();
    var mediaFileId = session.getMediaFileId();
    if (session.getNormalEnd().isPresent()) {
      producerLifecycle.registerHls(session);
      return Outcome.accepted(session);
    }

    startAtTheStartSegment(session);
    // A refused stream ID must leave its earlier stream session's state and producers alone.
    producerLifecycle.registerHls(session);
    unservedSegments.streamSessionStarts(sessionId);
    try {
      session = producerLifecycle.startFirstListedVariant(session);
    } catch (NoFreeJobSlotException _) {
      // Another start took the last free job slot after this admission, so nothing was dispatched.
      discardRefusedStartup(sessionId);
      return Outcome.rejected(refuseForLackOfCapacity(CapacityRefusal.NO_FREE_WORKER_SLOT));
    } catch (RuntimeException startupFailure) {
      rollbackFailedStartup(sessionId, startupFailure);
      throw startupFailure;
    }
    log.info(
        "Created streaming session {} for media file {} (mode: {}, variants: {})",
        sessionId,
        mediaFileId,
        decision.transcodeMode(),
        variants.size());

    return Outcome.accepted(session);
  }

  // Every ladder variant runs the encoder a new variant would run now on a free worker that can run
  // the session. A resume past the media end starts no job (ADR 0064), so a busy such worker's or
  // one the decision read also serves. The setting gives the preset (ADR 0098).
  private Optional<Map<String, VariantEncoder>> chooseVariantEncoders(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request, Admission admission) {
    var decision = admission.decision();
    var variants = admission.variants();
    if (variants.isEmpty()) {
      return Optional.of(Map.of());
    }

    var encoder = transcodeExecutor.encoders(FREE_NOW, decision).preferredFor(decision);
    if (resumesPastMediaEnd(command, request, decision)) {
      encoder =
          encoder
              .or(() -> transcodeExecutor.encoders(VERIFIED, decision).preferredFor(decision))
              .or(() -> EncoderInventory.preferredAmong(request.verifiedVideoEncoders(), decision));
    }

    var preset = serverSettings.resolveEncoderPreset(decision.videoCodecFamily());
    return encoder
        .map(chosen -> new VariantEncoder(chosen, preset))
        .map(chosen ->
            variants.stream()
                .collect(Collectors.toUnmodifiableMap(QualityVariant::label, _ -> chosen)));
  }

  // A playing encode can hold the only slot. Read worker-verified encoders without freeing a slot
  // or stopping a variant. The ladder can change a copy to an encode that pads the audio.
  @Override
  public Optional<Duration> copiedAudioEnd(
      CreateStreamSessionCommand command,
      MediaProbe source,
      Optional<StreamInfo> selectedSubtitle) {
    var workers = transcodeExecutor.verifiedVideoCodecFamiliesByWorker();
    var request =
        withWorkerSupport(command.decisionFor(source, workers).selectedSubtitle(selectedSubtitle));
    return transcodeDecisionService
        .preview(request)
        .or(() -> verifiedEncodeCandidate(request))
        .flatMap(candidate -> playableAdmission(request, candidate))
        .map(Admission::decision)
        .flatMap(decision ->
            MediaSegmentTimelines.endOfCopiedAudioSegment(source, decision, properties));
  }

  private TranscodeDecisionRequest withWorkerSupport(
      TranscodeDecisionRequest.TranscodeDecisionRequestBuilder builder) {
    var freeNow = transcodeExecutor.encoders(FREE_NOW);
    var request =
        builder
            .encodableVideoCodecFamilies(freeNow.codecFamilies())
            .hardwareEncodableVideoCodecFamilies(freeNow.hardwareCodecFamilies())
            .videoCopySupport(transcodeExecutor.videoCopySupportByWorker())
            .audioRenditionsDeliverable(transcodeExecutor.deliversAudioRenditions())
            .build();
    var verified = transcodeExecutor.encoders(VERIFIED);
    return request.toBuilder()
        .videoEncoders(freeNow.offersFor(request::encodesInSoftware))
        .verifiedVideoEncoders(verified.offersFor(request::encodesInSoftware))
        .build();
  }

  // A new audio track can end before the found end, at the end chosen for that track (ADR 0107).
  private Optional<Duration> fixedMediaEndFor(
      TranscodeDecisionRequest request, TranscodeDecision decision) {
    var probe = request.source();
    var chosenEnd =
        request
            .fixedMediaEnd()
            .or(() -> MediaSegmentTimelines.endOfCopiedAudioSegment(probe, decision, properties));
    if (request.foundMediaEnd().isEmpty()) {
      return chosenEnd;
    }

    return Optional.of(request.noLaterThanTheFoundEnd(chosenEnd.orElseGet(probe::mediaEnd)));
  }

  // Every playlist of an HLS stream session ends at its media end, which can lie before or after
  // the
  // duration that the container header states.
  private boolean resumesPastMediaEnd(
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request,
      TranscodeDecision decision) {
    var mediaEnd = fixedMediaEndFor(request, decision).orElseGet(request.source()::mediaEnd);
    return startsAtOrPast(command, mediaEnd);
  }

  // A finished resume needs a compatible format's grid, but no free encoder or job slot.
  private Optional<TranscodeDecision> finishedEncodeCandidate(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request) {
    if (command.startPosition().isEmpty()) {
      return Optional.empty();
    }

    return verifiedEncodeCandidate(request)
        .filter(decision ->
            playableAdmission(request, decision)
                .filter(admitted -> resumesPastMediaEnd(command, request, admitted.decision()))
                .isPresent());
  }

  @Override
  public boolean startAgain(@NonNull StreamSession session) {
    var sessionId = session.getSessionId();
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return startDirectPlayAgain(session);
    }

    if (session.getNormalEnd().isEmpty()) {
      startAtTheStartSegment(session);
    }

    if (!producerLifecycle.tryRegister(session)) {
      return false;
    }

    unservedSegments.streamSessionStarts(sessionId);
    log.info("Started streaming session {} again from its signed decisions", sessionId);
    return true;
  }

  private boolean startDirectPlayAgain(StreamSession session) {
    if (!producerLifecycle.tryRegister(session)) {
      return false;
    }

    log.info("Started direct-play streaming session {} again", session.getSessionId());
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

  // A direct-play stream session sends every audio track of the file, so its media end can lie
  // past the end of the session's own audio track.
  private Outcome<StreamSession, CreateStreamSessionRejection> startDirectPlay(
      CreateStreamSessionCommand command, StreamSession session) {
    if (session.getMediaEnd().isZero() || session.getMediaEnd().isNegative()) {
      return Outcome.rejected(new CreateStreamSessionRejection.NoMediaSegments());
    }

    if (startsAtOrPast(command, session.getMediaEnd())) {
      return Outcome.rejected(new CreateStreamSessionRejection.StartPositionOutOfRange());
    }

    runtimeRegistry.save(session);
    log.info(
        "Created direct-play streaming session {} for media file {}",
        command.streamSessionId(),
        command.mediaFileId());
    return Outcome.accepted(session);
  }

  private static boolean startsAtOrPast(CreateStreamSessionCommand command, Duration mediaEnd) {
    return command.startPosition().filter(start -> start.compareTo(mediaEnd) >= 0).isPresent();
  }

  private static StreamSession.StreamSessionBuilder sessionFor(
      CreateStreamSessionCommand command, MediaFile mediaFile, SessionMedia media) {
    return StreamSession.builder()
        .registration(StreamSessionRegistration.forStartOf(command.streamSessionId()))
        .playbackSessionId(command.playbackSessionId())
        .mediaFileId(command.mediaFileId())
        .authority(command.identity().playbackAuthority())
        .sourcePath(FilepathCodec.decode(mediaFile.getFilepathUri()))
        .subtitles(media.subtitles())
        .subtitleMode(media.subtitleMode())
        .subtitleModeAfterOff(media.subtitleModeAfterOff())
        .options(command.options())
        .startPosition(command.startPosition().orElse(null))
        .createdAt(Instant.now());
  }

  // The decision that a stream session starts with, and the variants of its ladder.
  private record Admission(TranscodeDecision decision, List<QualityVariant> variants) {}

  // The worker's job and the playlists read the audio step that an encode's ladder takes (ADR
  // 0050); a copy's decision already holds the step beside the copy.
  private Outcome<Admission, CreateStreamSessionRejection> admission(
      TranscodeDecisionRequest request, TranscodeDecision decision) {
    var profile = decision.encodeCodecProfile();
    if (profile.isEmpty()) {
      return Outcome.accepted(new Admission(decision, List.of()));
    }

    if (decision.outputFrameRate().isEmpty()) {
      return Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown());
    }

    var ladder = encodedLadder(request, decision, profile.get());
    if (ladder.variants().isEmpty()) {
      return Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize());
    }

    return Outcome.accepted(
        new Admission(
            transcodeDecisionService.withAudioStep(request, decision, ladder.audio()),
            ladder.variants()));
  }

  private Optional<Admission> playableAdmission(
      TranscodeDecisionRequest request, TranscodeDecision decision) {
    return admission(request, decision).fold(Optional::of, _ -> Optional.empty());
  }

  // A stopped left variant's worker may encode a codec family in hardware that no free worker
  // encoded before, so the stream session is decided again against the encoders free now.
  private Optional<Admission> admissionWithEncodersFreeNow(TranscodeDecisionRequest request) {
    var freeNow = withEncodersFreeNow(request);
    return transcodeDecisionService
        .decide(freeNow)
        .flatMap(decision -> playableAdmission(freeNow, decision));
  }

  // An encode whose workers have no free slot is decided once one frees. A left variant never keeps
  // a new stream session out (ADR 0019), so the server stops one on such a worker and decides
  // again; an encode no worker can run stops nothing.
  private Optional<TranscodeDecision> decideAfterStoppingALeftVariant(
      UUID sessionId, TranscodeDecisionRequest request) {
    var excludedFamilies = new HashSet<>(request.excludedEncodeCodecFamilies());
    var candidate = stoppableEncodeCandidate(request, excludedFamilies);
    if (candidate.isEmpty()) {
      return Optional.empty();
    }

    // When no left variant runs on a worker that encodes the preferred family, the next family's
    // workers may still hold one.
    while (candidate.isPresent()
        && !stopLeftVariantForTheFamilyOf(sessionId, request, candidate.get())) {
      excludedFamilies.add(candidate.get().videoCodecFamily());
      candidate = stoppableEncodeCandidate(request, excludedFamilies);
    }

    // The first decision already refused a copy, so only an encode is decided again. The stopped
    // variant's worker may encode a family in hardware that no free worker encoded before.
    return transcodeDecisionService.decide(
        withEncodersFreeNow(request).toBuilder()
            .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .build());
  }

  // Only some workers may write the candidate's 10-bit or HDR output, so a left variant on a worker
  // that writes the codec family in 8-bit SDR also makes room when the request may encode 8-bit SDR
  // and the client plays it. An 8-bit HEVC encode is H.265 Main, not Main 10 (#58).
  private boolean stopLeftVariantForTheFamilyOf(
      UUID sessionId, TranscodeDecisionRequest request, TranscodeDecision candidate) {
    if (producerLifecycle.stopLeftVariantOfAnotherStreamSession(sessionId, candidate)) {
      return true;
    }

    var eightBitProfile = candidate.encodeCodecProfile().map(EncodeCodecProfile::eightBitProfile);
    return request.mayEncode(EncodeFormat.SDR_8_BIT)
        && !candidate.videoEncodeFormat().equals(EncodeFormat.SDR_8_BIT)
        && eightBitProfile
            .filter(profile ->
                TranscodeDecisionService.acceptsEightBitSdrEncode(
                    request.capabilityDeclaration(), request.source(), profile))
            .isPresent()
        && producerLifecycle.stopLeftVariantOfAnotherStreamSession(
            sessionId,
            candidate.toBuilder()
                .encodeCodecProfile(eightBitProfile)
                .videoEncodeFormat(EncodeFormat.SDR_8_BIT)
                .build());
  }

  // The request as the workers' encoders with a free slot stand now.
  private TranscodeDecisionRequest withEncodersFreeNow(TranscodeDecisionRequest request) {
    var freeNow = transcodeExecutor.encoders(FREE_NOW);
    return request.toBuilder()
        .encodableVideoCodecFamilies(freeNow.codecFamilies())
        .hardwareEncodableVideoCodecFamilies(freeNow.hardwareCodecFamilies())
        .videoEncoders(freeNow.offersFor(request::encodesInSoftware))
        .build();
  }

  private Optional<TranscodeDecision> stoppableEncodeCandidate(
      TranscodeDecisionRequest request, Set<String> excludedFamilies) {
    if (!transcodeExecutor.isHealthy()) {
      return Optional.empty();
    }

    return verifiedEncodeCandidate(
            request.toBuilder().excludedEncodeCodecFamilies(excludedFamilies).build())
        .filter(decision -> playableAdmission(request, decision).isPresent());
  }

  private CreateStreamSessionRejection unavailableVideoFormat(TranscodeDecisionRequest request) {
    if (!transcodeExecutor.isHealthy()) {
      return refuseForLackOfCapacity(CapacityRefusal.NO_CONNECTED_WORKER);
    }

    // Judged from the stream session's read of the connected workers alone, so a worker that
    // disconnects during the refusal neither hides its busy encoder nor counts as missing one.
    if (verifiedEncodeCandidate(request).isPresent()) {
      return refuseForLackOfCapacity(CapacityRefusal.NO_ENCODER_WITH_FREE_SLOT);
    }

    // A codec family that encodes in software may have no software encoder on a connected worker.
    // When the client plays that family, capacity refuses the stream session (ADR 0100).
    if (isContinuationWithoutASoftwareEncoder(request)
        || verifiedEncodeCandidate(request.withTheAwaitedSoftwareEncoders()).isPresent()) {
      return refuseForLackOfCapacity(CapacityRefusal.NO_SOFTWARE_ENCODER_AFTER_HARDWARE_FAILURE);
    }

    encodeCandidateMissingAnEncoder(request).ifPresent(this::countMissingEncoderSession);
    return new CreateStreamSessionRejection.NoEligibleVideoFormat();
  }

  // The client played the encode that a software continuation continues, and a worker stops
  // offering a failed hardware encoder before it reports the failure (ADR 0044).
  private static boolean isContinuationWithoutASoftwareEncoder(TranscodeDecisionRequest request) {
    return request
        .softwareContinuation()
        .map(SoftwareContinuation::codecFamily)
        .filter(family -> hasNoEncoderOf(request.verifiedVideoEncoders(), family))
        .isPresent();
  }

  private static boolean hasNoEncoderOf(List<WorkerVerifiedEncoder> encoders, String codecFamily) {
    return encoders.stream()
        .noneMatch(encoder -> encoder.backend().codecFamily().equals(codecFamily));
  }

  // The encode that connected workers would run if each had an encoder for every codec family
  // that the server encodes. No worker has an encoder for its codec family, or the session would
  // have had a verified encode candidate.
  private Optional<TranscodeDecision> encodeCandidateMissingAnEncoder(
      TranscodeDecisionRequest request) {
    return encodeCandidate(request, Set.copyOf(EncodeCodecProfile.codecFamilyNames()))
        .filter(decision -> playableAdmission(request, decision).isPresent());
  }

  private void countMissingEncoderSession(TranscodeDecision decision) {
    Counter.builder(MISSING_ENCODER_SESSIONS_METRIC)
        .description(
            "Stream sessions that need an encode in a codec family for which no connected worker"
                + " has a worker-verified encoder")
        .tag("codec_family", decision.videoCodecFamily())
        .register(meterRegistry)
        .increment();
  }

  // Refresh hardware preference even on busy workers, keeping the offers and their features
  // from the request that the server is deciding.
  private Optional<TranscodeDecision> verifiedEncodeCandidate(TranscodeDecisionRequest request) {
    return encodeCandidate(
        request.toBuilder()
            .hardwareEncodableVideoCodecFamilies(
                transcodeExecutor.encoders(VERIFIED).hardwareCodecFamilies())
            .videoEncoders(request.verifiedVideoEncoders())
            .build(),
        request.verifiedVideoCodecFamilies());
  }

  // The encode that workers could run if they encoded exactly these codec families. It reads no
  // worker state, so a caller decides from the workers that it has read.
  private Optional<TranscodeDecision> encodeCandidate(
      TranscodeDecisionRequest request, Set<String> encodableVideoCodecFamilies) {
    return transcodeDecisionService.decide(
        request.toBuilder()
            .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .encodableVideoCodecFamilies(encodableVideoCodecFamilies)
            .build());
  }

  private CreateStreamSessionRejection refuseForLackOfCapacity(CapacityRefusal refusal) {
    meterRegistry
        .counter(CAPACITY_REFUSALS_METRIC, "cause", refusal.name().toLowerCase(Locale.ROOT))
        .increment();
    return new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
  }

  private void discardRefusedStartup(UUID sessionId) {
    if (producerLifecycle.removeSession(sessionId)) {
      cleanUpDestroyed(sessionId, unservedSegments::countAfterSessionStartFailed);
    }
  }

  private void rollbackFailedStartup(UUID sessionId, RuntimeException startupFailure) {
    try {
      if (producerLifecycle.removeSession(sessionId)) {
        tearDown(sessionId, unservedSegments::countAfterSessionStartFailed)
            .forEach(startupFailure::addSuppressed);
      }
    } catch (RuntimeException removalFailure) {
      startupFailure.addSuppressed(removalFailure);
    }
  }

  @Override
  public Optional<StreamSession> accessSession(PlaybackRequest request) {
    var session =
        runtimeRegistry
            .findById(request.streamSessionId())
            .filter(found -> found.getDelivery() == request.delivery());
    if (session.isEmpty()) {
      return Optional.empty();
    }

    var identity = request.identity();
    var authority = session.get().getAuthority();
    if (identity.profileId() == null || !identity.playbackAuthority().equals(authority)) {
      return Optional.empty();
    }

    // The live check can wait on PostgreSQL past the session timeout, so the request counts first.
    runtimeRegistry.touch(request.streamSessionId(), Instant.now());
    return switch (authorityGate.decide(identity, authority)) {
      case ALLOWED -> session;
      case DENIED -> Optional.empty();
      case UNAVAILABLE -> throw new AuthorizationUnavailableException();
    };
  }

  @Override
  public void destroySession(UUID sessionId) {
    if (producerLifecycle.removeSession(sessionId)) {
      cleanUpDestroyed(sessionId, unservedSegments::countAfterSessionEnded);
    }
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      @NonNull UUID sessionId,
      @NonNull Instant cutoff,
      @NonNull Consumer<StreamSession> closeOwningPlaybackSession) {
    var removed = producerLifecycle.removeSessionIfLastAccessedBefore(sessionId, cutoff);
    removed.ifPresent(session ->
        cleanUpAfter(
            closeOwningPlaybackSession, session, unservedSegments::countAfterSessionEnded));
    return removed.isPresent();
  }

  @Override
  public boolean evictSessionIfLastAccessedBefore(
      @NonNull UUID sessionId,
      @NonNull Instant cutoff,
      @NonNull Consumer<StreamSession> closeOwningPlaybackSession) {
    var removed = producerLifecycle.removeSessionIfLastAccessedBefore(sessionId, cutoff);
    removed.ifPresent(session ->
        cleanUpAfter(
            closeOwningPlaybackSession, session, unservedSegments::countAfterDiskPressureEviction));
    return removed.isPresent();
  }

  private void cleanUpAfter(
      Consumer<StreamSession> closeOwningPlaybackSession,
      StreamSession removed,
      Consumer<UUID> countUnservedSegments) {
    try {
      closeOwningPlaybackSession.accept(removed);
    } finally {
      cleanUpDestroyed(removed.getSessionId(), countUnservedSegments);
    }
  }

  private void cleanUpDestroyed(UUID sessionId, Consumer<UUID> countUnservedSegments) {
    var failures = tearDown(sessionId, countUnservedSegments);
    if (!failures.isEmpty()) {
      var first = failures.getFirst();
      failures.stream().skip(1).forEach(first::addSuppressed);
      throw first;
    }

    log.info("Destroyed streaming session {}", sessionId);
  }

  // The session is already unreachable, so every step runs even after an earlier one fails: a
  // failed stop must not orphan its segments. Returns the failures in step order.
  private List<RuntimeException> tearDown(UUID sessionId, Consumer<UUID> countUnservedSegments) {
    var failures = new ArrayList<RuntimeException>();
    runCollectingFailure(failures, () -> producerLifecycle.stopForDestroy(sessionId));
    runCollectingFailure(failures, () -> segmentStore.deleteSession(sessionId));
    runCollectingFailure(failures, () -> countUnservedSegments.accept(sessionId));
    runCollectingFailure(failures, () -> deliveryCoordinator.forgetSession(sessionId));
    return failures;
  }

  private static void runCollectingFailure(List<RuntimeException> failures, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException failure) {
      failures.add(failure);
    }
  }

  @Override
  public void destroySession(UUID sessionId, UUID profileId) {
    var session = runtimeRegistry.findById(sessionId);
    if (session.isEmpty()) {
      return;
    }
    // Leave the session unchanged and return normally to conceal its existence from other
    // Profiles. Log the ownership mismatch so operators can diagnose incorrect access attempts.
    if (!session.get().isOwnedBy(profileId)) {
      log.warn("Destroy for session {} rejected: profile {} does not own it", sessionId, profileId);
      return;
    }
    destroySession(sessionId);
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

  // Every encode runs as a variant of the ladder; a copy keeps the source and the session's audio
  // and has no ladder.
  private QualityLadder encodedLadder(
      TranscodeDecisionRequest decisionRequest,
      TranscodeDecision decision,
      EncodeCodecProfile codecProfile) {
    var declaration = decisionRequest.capabilityDeclaration();
    var request =
        QualityLadderRequest.builder()
            .probe(decisionRequest.source())
            .viewerLimits(decisionRequest.viewerLimits().forEncodedLadder())
            .capabilityDeclaration(declaration)
            .codecProfile(codecProfile)
            .encodeFormat(decision.videoEncodeFormat())
            // The stream session refuses an encode without an output frame rate before it sizes a
            // variant.
            .frameRate(decision.outputFrameRate().orElseThrow())
            .audioSteps(transcodeDecisionService.audioSteps(decisionRequest, decision))
            .stepCost(
                step -> transcodeDecisionService.audioStepCost(decisionRequest, decision, step))
            .build();
    var ladder = qualityLadderService.generateVariants(request);
    return ladder.inPlaylistOrder(request.stepCost().applyAsLong(ladder.audio()));
  }

  // Creating a stream session starts one job attempt, so a session needs one free slot whatever
  // the size of its ladder.
  private Optional<CapacityRefusal> capacityRefusalFor(TranscodeDecision decision) {
    if (!transcodeExecutor.isHealthy()) {
      return Optional.of(CapacityRefusal.NO_CONNECTED_WORKER);
    }

    if (transcodeExecutor.availableSlots(VariantRequirements.initial(decision)) <= 0) {
      return Optional.of(CapacityRefusal.NO_FREE_WORKER_SLOT);
    }

    return Optional.empty();
  }

  private static boolean isSlotShortage(CapacityRefusal refusal) {
    return switch (refusal) {
      case NO_FREE_WORKER_SLOT -> true;
      case NO_CONNECTED_WORKER,
          NO_ENCODER_WITH_FREE_SLOT,
          NO_SOFTWARE_ENCODER_AFTER_HARDWARE_FAILURE ->
          false;
    };
  }

  // Why a stream session could not start now, as the capacity refusal metric names it.
  private enum CapacityRefusal {
    NO_CONNECTED_WORKER,
    NO_ENCODER_WITH_FREE_SLOT,
    NO_FREE_WORKER_SLOT,
    NO_SOFTWARE_ENCODER_AFTER_HARDWARE_FAILURE
  }
}
