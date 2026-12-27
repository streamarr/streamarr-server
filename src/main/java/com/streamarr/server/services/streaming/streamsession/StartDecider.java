package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.MAKES_ROOM;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;

import com.streamarr.server.domain.streaming.AudioSteps;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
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
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * Decides whether a stream session may start now, and with which format, variants and encoders. It
 * reads what the connected workers can run, and it starts and stops nothing.
 */
@Builder
final class StartDecider {

  private static final String CAPACITY_REFUSALS_METRIC = "streamarr.streaming.capacity_refusals";
  private static final String MISSING_ENCODER_SESSIONS_METRIC =
      "streamarr.streaming.missing_encoder_sessions";

  private final ConnectedWorkers connectedWorkers;
  private final TranscodeDecisionService transcodeDecisionService;
  private final QualityLadderService qualityLadderService;
  private final ServerSettingsService serverSettings;
  private final StreamingProperties properties;
  private final MeterRegistry meterRegistry;

  /** Counts the refusals that metrics report. */
  StartDecision decide(@NonNull CreateStreamSessionCommand command, @NonNull SessionMedia media) {
    var source = media.probe();
    if (MediaSegmentTimelines.of(source, properties).mediaSegmentCount() == 0) {
      return new StartDecision.Refused(new CreateStreamSessionRejection.NoMediaSegments());
    }

    var picture = source.displayedSize();
    if (picture.width() <= 0 || picture.height() <= 0) {
      return new StartDecision.Refused(new CreateStreamSessionRejection.InvalidPictureSize());
    }

    // Direct play uses no worker time, so it needs no connected worker (ADR 0045).
    return switch (transcodeDecisionService.decideDirectPlay(
        directPlayRequestFor(command, media))) {
      case DirectPlayChoice.Accepted(var container, var audioTrackPosition) ->
          new StartDecision.DirectPlay(source, container, audioTrackPosition);
      case DirectPlayChoice.Refused(var refusals) -> decideHls(command, media, refusals);
    };
  }

  /**
   * Why the stream session of a direct-play plan may not start. It sends every audio track of the
   * file, so its media end can lie past the end of the session's own audio track.
   */
  Optional<CreateStreamSessionRejection> refuseDirectPlay(@NonNull StreamSession session) {
    var mediaEnd = session.getMediaEnd();
    if (mediaEnd.isZero() || mediaEnd.isNegative()) {
      return Optional.of(new CreateStreamSessionRejection.NoMediaSegments());
    }

    if (isAtOrPast(session.getStartPosition(), mediaEnd)) {
      return Optional.of(new CreateStreamSessionRejection.StartPositionOutOfRange());
    }

    return Optional.empty();
  }

  boolean hasConnectedWorker() {
    return !connectedWorkers.verifiedVideoCodecFamiliesByWorker().isEmpty();
  }

  /** {@link StreamingService#copiedAudioEnd}, which reserves nothing. */
  Optional<Duration> copiedAudioEnd(
      CreateStreamSessionCommand command,
      MediaProbe source,
      Optional<StreamInfo> selectedSubtitle) {
    // A playing encode can hold the only slot. Read worker-verified encoders without freeing a slot
    // or stopping a variant. The ladder can change a copy to an encode that pads the audio.
    var workers = connectedWorkers.verifiedVideoCodecFamiliesByWorker();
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

  private StartDecision decideHls(
      CreateStreamSessionCommand command,
      SessionMedia media,
      List<DecisionReason> directPlayRefusals) {
    // Without a connected worker no encoder is verified. That moment must not read as faulty
    // workers and admit a copy over the viewer's limits once a worker connects.
    var verifiedWorkers = connectedWorkers.verifiedVideoCodecFamiliesByWorker();
    if (verifiedWorkers.isEmpty()) {
      return new StartDecision.Refused(
          refuseForLackOfCapacity(CapacityRefusal.NO_CONNECTED_WORKER));
    }

    var unranked =
        withWorkerSupport(
            command
                .decisionFor(media.probe(), verifiedWorkers)
                .directPlayRefusals(directPlayRefusals)
                .selectedSubtitle(media.selectedSubtitle()));
    var request = withRankedDefaultTrack(command, unranked);
    var candidate =
        transcodeDecisionService
            .decide(request)
            .or(() -> encodeCandidateAtOrPastMediaEnd(command, request));
    return candidate
        .map(decision -> decideWith(command, request, decision))
        .orElseGet(() ->
            askForRoom(
                new RoomRequest(
                    request,
                    List.of(),
                    () -> new StartDecision.Refused(unavailableVideoFormat(request)))));
  }

  // The encoders whose workers were asked to make room, and the answer when none is left to ask.
  private record RoomRequest(
      TranscodeDecisionRequest request,
      List<WorkerVerifiedEncoder> asked,
      Supplier<StartDecision> refusal) {

    private RoomRequest havingAsked(WorkerVerifiedEncoder encoder) {
      return new RoomRequest(request, with(asked, encoder), refusal);
    }
  }

  private static List<WorkerVerifiedEncoder> with(
      List<WorkerVerifiedEncoder> encoders, WorkerVerifiedEncoder another) {
    return Stream.concat(encoders.stream(), Stream.of(another)).toList();
  }

  // Only the worker knows whether a left variant can stop there, so the server starts an encode
  // without looking for one (ADR 0089). A stream session keeps its encoder, so each encoder that
  // such workers offer gets a plan of its own.
  private StartDecision askForRoom(RoomRequest room) {
    return askForRoom(room, List.of());
  }

  // An unusable encoder had no worker that makes room and can run the job. The next plan looks at
  // it again, because another worker with that encoder can connect during the wait for room.
  private StartDecision askForRoom(RoomRequest room, List<WorkerVerifiedEncoder> unusable) {
    var offered = connectedWorkers.encoders(MAKES_ROOM).without(room.asked()).without(unusable);
    if (offered.isEmpty()) {
      return room.refusal().get();
    }

    var request =
        withEncoders(room.request(), offered).toBuilder()
            .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .build();
    var admission =
        transcodeDecisionService
            .decide(request)
            .flatMap(decision -> playableAdmission(request, decision));
    if (admission.isEmpty()) {
      return room.refusal().get();
    }

    var decision = admission.get().decision();
    var encoder =
        connectedWorkers
            .encoders(MAKES_ROOM, decision)
            .without(room.asked())
            .preferredFor(decision);
    if (encoder.isEmpty()) {
      return offered
          .preferredFor(decision)
          .map(another -> askForRoom(room, with(unusable, another)))
          .orElseGet(room.refusal());
    }

    return ladderPlan(room.request(), admission.get(), withPreset(encoder.get(), decision))
        .asksFullWorkers(true)
        .whenNoWorkerHasRoom(() -> askForRoom(room.havingAsked(encoder.get())))
        .build();
  }

  private StartDecision decideWith(
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request,
      TranscodeDecision candidate) {
    return admission(request, candidate)
        .fold(
            admission -> decideAdmitted(command, request, admission),
            rejections -> new StartDecision.Refused(rejections.getFirst()));
  }

  private StartDecision decideAdmitted(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request, Admission admission) {
    if (startsAtOrPastMediaEnd(command, request, admission.decision())) {
      return plan(command, request, admission);
    }

    var refusal = capacityRefusalFor(admission.decision());
    if (refusal.isEmpty()) {
      return plan(command, request, admission);
    }

    Supplier<StartDecision> refused =
        () -> new StartDecision.Refused(refuseForLackOfCapacity(refusal.get()));
    // No worker can run a copy that finds no place, whatever stops there.
    return admission.decision().transcodeMode().copiesVideo()
        ? refused.get()
        : startElsewhere(request, refused);
  }

  // The chosen encoder lost its last place before the start. Another worker that can encode for the
  // viewer can still be free, so the server tries each free encoder before it asks for room.
  private StartDecision startElsewhere(
      TranscodeDecisionRequest request, Supplier<StartDecision> refusal) {
    return startOnAFreeWorker(new RoomRequest(request, List.of(), refusal), List.of(), List.of());
  }

  // A planned encoder found no place at its start. An unusable one had no free worker that could
  // run the job, but such a worker can still become free. Each round adds a new encoder to one of
  // the two lists, so the rounds end.
  private StartDecision startOnAFreeWorker(
      RoomRequest room, List<WorkerVerifiedEncoder> planned, List<WorkerVerifiedEncoder> unusable) {
    var free = connectedWorkers.encoders(FREE_NOW).without(planned).without(unusable);
    var request = withEncoders(room.request(), free);
    var admission =
        transcodeDecisionService
            .preview(request)
            .flatMap(decision -> playableAdmission(request, decision));
    if (admission.isEmpty()) {
      return askForRoom(room);
    }

    var decision = admission.get().decision();
    var encoder =
        connectedWorkers.encoders(FREE_NOW, decision).without(planned).preferredFor(decision);
    if (encoder.isEmpty()) {
      return free.preferredFor(decision)
          .map(another -> startOnAFreeWorker(room, planned, with(unusable, another)))
          .orElseGet(() -> askForRoom(room));
    }

    return ladderPlan(room.request(), admission.get(), withPreset(encoder.get(), decision))
        .whenNoWorkerHasRoom(() -> startOnAFreeWorker(room, with(planned, encoder.get()), unusable))
        .build();
  }

  private StartDecision plan(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request, Admission admission) {
    // Another start can take the last free place before this one starts.
    Supplier<StartDecision> refusal =
        () ->
            new StartDecision.Refused(refuseForLackOfCapacity(CapacityRefusal.NO_FREE_WORKER_SLOT));
    var decision = admission.decision();
    if (decision.transcodeMode().copiesVideo()) {
      return copyDecision(
          command,
          request,
          copyPlan(request, admission).asksFullWorkers(true).whenNoWorkerHasRoom(refusal).build());
    }

    var encoder = chooseEncoder(command, request, decision);
    if (encoder.isEmpty()) {
      return startElsewhere(
          request, () -> new StartDecision.Refused(unavailableVideoFormat(request)));
    }

    return ladderPlan(request, admission, withPreset(encoder.get(), decision))
        .whenNoWorkerHasRoom(() -> startElsewhere(request, refusal))
        .build();
  }

  private StartDecision copyDecision(
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request,
      StartDecision.Hls copy) {
    if (!copy.variants().isEmpty()
        || command.copyPlaysOverTheUploadBudget()
        || request.viewerLimits().quality() != VideoQuality.AUTO) {
      return copy;
    }

    return new StartDecision.LoneAutoCopy(copy, () -> encodeInPlaceOf(copy, command, request));
  }

  // The copy plays without this encode, so the encode asks for no room and counts no refusal. Its
  // last segment can be shorter than the copy's, so it can end before the viewer's position.
  private Optional<StartDecision.Hls> encodeInPlaceOf(
      StartDecision.Hls copy,
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request) {
    var withoutTheCopy = withoutTheCopy(command, request);
    return transcodeDecisionService
        .decide(withoutTheCopy)
        .flatMap(decision -> playableAdmission(withoutTheCopy, decision))
        .filter(admission -> !startsAtOrPastMediaEnd(command, withoutTheCopy, admission.decision()))
        .flatMap(admission ->
            chooseEncoder(command, withoutTheCopy, admission.decision())
                .map(encoder ->
                    ladderPlan(withoutTheCopy, admission, withPreset(encoder, admission.decision()))
                        .whenNoWorkerHasRoom(copy.whenNoWorkerHasRoom())
                        .build()));
  }

  // This encode continues no earlier one, so it is free to choose another codec family and range.
  // What failed in a lower variant beside the copy stays out, in software too (ADR 0086).
  private TranscodeDecisionRequest withoutTheCopy(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request) {
    var encodeOnly =
        withEncoders(request, connectedWorkers.encoders(FREE_NOW)).toBuilder()
            .copyRefusal(Optional.of(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET))
            .softwareContinuation(Optional.empty())
            .build();
    return command.failedLowerVariant().map(encodeOnly::without).orElse(encodeOnly);
  }

  // A copy starts alone when no worker has an encoder that can run its lower variants.
  private StartDecision.Hls.HlsBuilder copyPlan(
      TranscodeDecisionRequest request, Admission admission) {
    return admission
        .decision()
        .lowerVariantDecision()
        .filter(_ -> !admission.variants().isEmpty())
        .flatMap(this::chooseLowerVariantEncoder)
        .map(encoder -> ladderPlan(request, admission, encoder))
        .orElseGet(() ->
            hlsPlan(request, admission.decision().withoutLowerVariants())
                .variants(List.of())
                .variantEncoders(Map.of()));
  }

  // Every variant of the ladder runs the same encoder.
  private StartDecision.Hls.HlsBuilder ladderPlan(
      TranscodeDecisionRequest request, Admission admission, VariantEncoder encoder) {
    var variants = admission.variants();
    return hlsPlan(request, admission.decision())
        .variants(variants)
        .variantEncoders(
            variants.stream()
                .collect(Collectors.toUnmodifiableMap(QualityVariant::label, _ -> encoder)));
  }

  private StartDecision.Hls.HlsBuilder hlsPlan(
      TranscodeDecisionRequest request, TranscodeDecision decision) {
    return StartDecision.Hls.builder()
        .source(request.source())
        .transcodeDecision(decision)
        .fixedMediaEnd(fixedMediaEndFor(request, decision));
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

  private TranscodeDecisionRequest withWorkerSupport(
      TranscodeDecisionRequest.TranscodeDecisionRequestBuilder builder) {
    var freeNow = connectedWorkers.encoders(FREE_NOW);
    var request =
        builder
            .encodableVideoCodecFamilies(freeNow.codecFamilies())
            .hardwareEncodableVideoCodecFamilies(freeNow.hardwareCodecFamilies())
            .videoCopySupport(connectedWorkers.videoCopySupportByWorker())
            .audioRenditionsDeliverable(connectedWorkers.deliversAudioRenditions())
            .build();
    var verified = connectedWorkers.encoders(VERIFIED);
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
  // the duration that the container header states.
  private boolean startsAtOrPastMediaEnd(
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request,
      TranscodeDecision decision) {
    var mediaEnd = fixedMediaEndFor(request, decision).orElseGet(request.source()::mediaEnd);
    return isAtOrPast(command.startPosition(), mediaEnd);
  }

  // A start at or past the media end needs a compatible format's grid, but no free encoder and no
  // room.
  private Optional<TranscodeDecision> encodeCandidateAtOrPastMediaEnd(
      CreateStreamSessionCommand command, TranscodeDecisionRequest request) {
    if (command.startPosition().isEmpty()) {
      return Optional.empty();
    }

    return verifiedEncodeCandidate(request)
        .filter(decision ->
            playableAdmission(request, decision)
                .filter(admitted -> startsAtOrPastMediaEnd(command, request, admitted.decision()))
                .isPresent());
  }

  private static boolean isAtOrPast(Optional<Duration> startPosition, Duration mediaEnd) {
    return startPosition.filter(start -> start.compareTo(mediaEnd) >= 0).isPresent();
  }

  // The decision that a stream session starts with, and the variants of its ladder.
  private record Admission(TranscodeDecision decision, List<QualityVariant> variants) {}

  // The worker's job and the playlists read the audio step that an encode's ladder takes (ADR
  // 0050); a copy's decision already holds the step beside the copy.
  private Outcome<Admission, CreateStreamSessionRejection> admission(
      TranscodeDecisionRequest request, TranscodeDecision decision) {
    if (decision.encodeCodecProfile().isEmpty()) {
      return Outcome.accepted(new Admission(decision, lowerVariantsOf(request, decision)));
    }

    if (decision.outputFrameRate().isEmpty()) {
      return Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown());
    }

    var ladder = encodedLadder(request, decision);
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

  private static TranscodeDecisionRequest withEncoders(
      TranscodeDecisionRequest request, EncoderInventory encoders) {
    return request.toBuilder()
        .encodableVideoCodecFamilies(encoders.codecFamilies())
        .hardwareEncodableVideoCodecFamilies(encoders.hardwareCodecFamilies())
        .videoEncoders(encoders.offersFor(request::encodesInSoftware))
        .build();
  }

  private CreateStreamSessionRejection unavailableVideoFormat(TranscodeDecisionRequest request) {
    if (!connectedWorkers.isHealthy()) {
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
                connectedWorkers.encoders(VERIFIED).hardwareCodecFamilies())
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

  // Every encode runs the encoder a new variant would run now on a free worker that can run the
  // session. A start at or past the media end starts no job (ADR 0064), so a busy such worker's or
  // one the decision read also serves.
  private Optional<WorkerVerifiedEncoder> chooseEncoder(
      CreateStreamSessionCommand command,
      TranscodeDecisionRequest request,
      TranscodeDecision decision) {
    var encoder = connectedWorkers.encoders(FREE_NOW, decision).preferredFor(decision);
    if (!startsAtOrPastMediaEnd(command, request, decision)) {
      return encoder;
    }

    return encoder
        .or(() -> connectedWorkers.encoders(VERIFIED, decision).preferredFor(decision))
        .or(() -> EncoderInventory.preferredAmong(request.verifiedVideoEncoders(), decision));
  }

  // A lower variant starts once the player switches to it, or first when the upload budget leaves
  // the copy out. Neither is now, so a busy worker's encoder also serves.
  private Optional<VariantEncoder> chooseLowerVariantEncoder(TranscodeDecision lowerVariant) {
    return connectedWorkers
        .encoders(FREE_NOW, lowerVariant)
        .preferredFor(lowerVariant)
        .or(() -> connectedWorkers.encoders(VERIFIED, lowerVariant).preferredFor(lowerVariant))
        .map(chosen -> withPreset(chosen, lowerVariant));
  }

  // The setting gives the preset (ADR 0098).
  private VariantEncoder withPreset(WorkerVerifiedEncoder encoder, TranscodeDecision encode) {
    return new VariantEncoder(
        encoder, serverSettings.resolveEncoderPreset(encode.videoCodecFamily()));
  }

  // Every encode runs as a variant of the ladder.
  private QualityLadder encodedLadder(
      TranscodeDecisionRequest decisionRequest, TranscodeDecision decision) {
    var request =
        ladderRequest(decisionRequest, decision)
            .audioSteps(transcodeDecisionService.audioSteps(decisionRequest, decision))
            .stepCost(
                step -> transcodeDecisionService.audioStepCost(decisionRequest, decision, step))
            .build();
    var ladder = qualityLadderService.generateVariants(request);
    return ladder.inPlaylistOrder(request.stepCost().applyAsLong(ladder.audio()));
  }

  // In Auto a copy lists the encoded variants of Auto's ladder below it (ADR 0050). They keep the
  // copy's audio, because every variant shares its audio renditions (ADR 0043).
  private List<QualityVariant> lowerVariantsOf(
      TranscodeDecisionRequest decisionRequest, TranscodeDecision copy) {
    var lowerVariant = copy.lowerVariantDecision();
    if (lowerVariant.isEmpty()) {
      return List.of();
    }

    var copyAudio = transcodeDecisionService.audioSteps(decisionRequest, copy).sessionAudio();
    var request =
        ladderRequest(decisionRequest, lowerVariant.get())
            .audioSteps(new AudioSteps(List.of(copyAudio)))
            .stepCost(step -> transcodeDecisionService.audioStepCost(decisionRequest, copy, step))
            .build();
    return qualityLadderService.variantsBelowCopy(
        request, transcodeDecisionService.knownCopyBandwidth(decisionRequest, copy));
  }

  // The stream session refuses an encode without an output frame rate before it sizes a variant.
  private static QualityLadderRequest.QualityLadderRequestBuilder ladderRequest(
      TranscodeDecisionRequest decisionRequest, TranscodeDecision encode) {
    return QualityLadderRequest.builder()
        .probe(decisionRequest.source())
        .viewerLimits(decisionRequest.viewerLimits().forEncodedLadder())
        .capabilityDeclaration(decisionRequest.capabilityDeclaration())
        .codecProfile(encode.encodeCodecProfile().orElseThrow())
        .encodeFormat(encode.videoEncodeFormat())
        .frameRate(encode.outputFrameRate().orElseThrow());
  }

  // Creating a stream session starts one job attempt, so a session needs one free slot whatever
  // the size of its ladder.
  private Optional<CapacityRefusal> capacityRefusalFor(TranscodeDecision decision) {
    if (!connectedWorkers.isHealthy()) {
      return Optional.of(CapacityRefusal.NO_CONNECTED_WORKER);
    }

    if (connectedWorkers.availableSlots(VariantRequirements.initial(decision)) <= 0) {
      return Optional.of(CapacityRefusal.NO_FREE_WORKER_SLOT);
    }

    return Optional.empty();
  }

  // Why a stream session could not start now, as the capacity refusal metric names it.
  private enum CapacityRefusal {
    NO_CONNECTED_WORKER,
    NO_ENCODER_WITH_FREE_SLOT,
    NO_FREE_WORKER_SLOT,
    NO_SOFTWARE_ENCODER_AFTER_HARDWARE_FAILURE
  }
}
