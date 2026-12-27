package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.WorkerEncoders.encodesVideo;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.streaming.remote.protocol.RemoteBitstreamRewriteMapper;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.BackgroundProbeCapacityControl;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCopyFeature;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class WorkerConnection extends JobAttemptRoute implements WorkerCapacityMeters.Session {
  private final JobAttempts jobAttempts;
  private final Set<Uuid> sourceNamespaceIds;
  private final Set<Integer> probeVersions;
  private final Set<Integer> measurementVersions;
  private final Set<Integer> bitstreamRewrites;
  private final Set<Integer> videoCopyFeatures;
  private final Set<Integer> audioFeatures;
  private final int maximumActiveVariants;
  private final GrantedProbeCapacities grantedProbeCapacities;
  final ProbeAttempts.Session probes;

  @Builder
  WorkerConnection(
      @NonNull UUID registeredWorkerId,
      @NonNull WorkerRegistration registration,
      @NonNull StreamObserver<EstablishWorkerSessionResponse> responseObserver,
      @NonNull JobAttempts jobAttempts,
      @NonNull ProbeAttempts.Session probes) {
    super(registeredWorkerId, registration, responseObserver);
    this.jobAttempts = jobAttempts;
    this.probes = probes;
    sourceNamespaceIds = Set.copyOf(registration.getCapabilities().getSourceNamespaceIdsList());
    probeVersions = Set.copyOf(registration.getCapabilities().getProbeVersionsList());
    measurementVersions = Set.copyOf(registration.getCapabilities().getMeasurementVersionsList());
    bitstreamRewrites = Set.copyOf(registration.getCapabilities().getBitstreamRewritesValueList());
    videoCopyFeatures = Set.copyOf(registration.getCapabilities().getVideoCopyFeaturesValueList());
    audioFeatures = Set.copyOf(registration.getCapabilities().getAudioFeaturesValueList());
    maximumActiveVariants = registration.getAvailableSlots();
    grantedProbeCapacities = new GrantedProbeCapacities(registration, probes);
  }

  void warnIfMissingEncoders() {
    var missing =
        new WorkerVerifiedCodecFamilies(registeredWorkerId, verifiedVideoCodecFamilies())
            .missingCodecFamilies();
    if (missing.isEmpty()) {
      return;
    }

    log.warn(
        "Worker {} has no worker-verified encoder for codec families {}, which the server encodes;"
            + " run the pinned worker image or rebuild its FFmpeg with them, then restart the"
            + " worker",
        registeredWorkerId,
        missing);
  }

  synchronized void replaceVideoEncoders(List<WorkerVerifiedVideoEncoder> replacements) {
    encoders.replaceCounted(replacements);
  }

  // The encoder is chosen under this monitor, so an encoder change cannot come between the
  // choice and the start command.
  synchronized JobDispatch tryDispatch(
      StreamSessionJob streamSessionJob, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var registration = streamSessionJob.registration();
    var job = streamSessionJob.job();
    var dispatch = match(job.getDecision(), pinnedEncoder);
    if (dispatch.isEmpty()
        || jobAttempts.terminalFailure(registration, job.getVariant().getVariantLabel()).isPresent()
        || !canAccessSource(job)) {
      return new JobDispatch.Refused(StartRefusal.INCOMPATIBLE);
    }

    if (needsAFreeSlot(streamSessionJob) && availableSlots() == 0) {
      return new JobDispatch.Refused(StartRefusal.NO_FREE_JOB_SLOT);
    }

    var sent = withSoftwareEncoderFlag(job, dispatch.get());
    return jobAttempts.start(this, streamSessionJob.toBuilder().job(sent).build(), dispatch.get());
  }

  // A full worker that may stop a left variant frees the slot itself.
  private boolean needsAFreeSlot(StreamSessionJob streamSessionJob) {
    var makesRoom = choosesPausesAndMakesRoom && streamSessionJob.mayStopLeftVariant();
    return !makesRoom
        && !RemoteVideoCopyRequirements.copiesVideo(streamSessionJob.job().getDecision());
  }

  // A job on a software encoder asks for it even where the worker counts it: the worker may offer
  // its hardware encoder again before it reads the job, and would then run that instead.
  private static VariantJob withSoftwareEncoderFlag(VariantJob job, VariantDispatch dispatch) {
    if (!(dispatch instanceof VariantDispatch.Encode(var encoder))
        || encoder.backend().kind() != EncoderBackend.Kind.SOFTWARE
        || job.getDecision().getVideo().getSoftwareEncoder()) {
      return job;
    }

    var flagged = job.toBuilder();
    flagged.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true);
    return flagged.build();
  }

  private boolean canAccessSource(VariantJob job) {
    return job.hasSource() && canAccessSourceNamespace(job.getSource().getSourceNamespaceId());
  }

  Optional<VariantDispatch> match(
      TranscodeDecision decision, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    if (!canDeliverAudio(decision) || !canDeliverVideoAsPlanned(decision.getVideo())) {
      return Optional.empty();
    }

    if (!encodesVideo(decision)) {
      return Optional.of(
          RemoteVideoCopyRequirements.copiesVideo(decision)
              ? new VariantDispatch.Copy()
              : new VariantDispatch.UnknownMode());
    }

    return encoders.choose(decision, pinnedEncoder).map(VariantDispatch.Encode::new);
  }

  // A rewrite or copy feature that the server's domain does not name yet, such as the profile 7
  // conversion, is one that no decision needs.
  WorkerVideoCopySupport videoCopySupport() {
    return WorkerVideoCopySupport.builder()
        .plannedOutput(
            videoCopyFeatures.contains(VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT_VALUE))
        .bitstreamRewrites(
            bitstreamRewrites.stream()
                .map(RemoteBitstreamRewriteMapper::fromProto)
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet()))
        .dolbyVisionSampleEntries(
            videoCopyFeatures.stream()
                .map(RemoteVideoCopyRequirements::dolbyVisionSampleEntry)
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet()))
        .build();
  }

  private boolean canDeliverVideoAsPlanned(VideoDecision video) {
    return bitstreamRewrites.containsAll(video.getBitstreamRewritesValueList())
        && videoCopyFeatures.containsAll(RemoteVideoCopyRequirements.features(video));
  }

  // A worker that knows no audio renditions reads a job with renditions as one without an audio
  // mode and refuses it (#1025).
  private boolean canDeliverAudio(TranscodeDecision decision) {
    return (!decision.hasAudioRenditions() || deliversAudioRenditions())
        && canEncodeAudioLayout(decision);
  }

  boolean deliversAudioRenditions() {
    return audioFeatures.contains(AudioFeature.AUDIO_FEATURE_RENDITIONS_VALUE);
  }

  private boolean canEncodeAudioLayout(TranscodeDecision decision) {
    return !RemoteAudioChannelLayouts.needsLayoutEncodingWorker(decision)
        || probeVersions.stream()
            .anyMatch(version ->
                Integer.compareUnsigned(version, ProbeVersion.FIRST_TO_ENCODE_NAMED_LAYOUTS) >= 0);
  }

  boolean canAccessSourceNamespace(Uuid sourceNamespaceId) {
    return sourceNamespaceIds.contains(sourceNamespaceId);
  }

  synchronized int availableSlots() {
    return Math.max(0, maximumActiveVariants - playbackSlotsInUse());
  }

  boolean canRunProbes(Uuid sourceNamespaceId, int probeVersion) {
    return probeVersions.contains(probeVersion) && canAccessSourceNamespace(sourceNamespaceId);
  }

  boolean canRunBitrateScanChunk(ProbeRequest request) {
    return !request.hasBitrateScanChunk()
        || measurementVersions.contains(request.getBitrateScanChunk().getMeasurementVersion());
  }

  @Override
  public int playbackSlots() {
    return maximumActiveVariants;
  }

  @Override
  public int playbackSlotsInUse() {
    return jobAttempts.slotsInUse(this);
  }

  @Override
  public int grantedUnits(ProbeKind kind) {
    return grantedProbeCapacities.units(kind);
  }

  @Override
  public int runningProbes(ProbeKind kind) {
    return kind.countIn(probes.runningKinds());
  }

  @Override
  public BackgroundProbeCapacityControl backgroundProbeCapacityControl() {
    return grantedProbeCapacities.backgroundProbeCapacityControl();
  }

  @Override
  public Set<String> verifiedVideoCodecFamilies() {
    return encoders.verifiedCodecFamilies();
  }

  void changeProbeCapacity(ProbeCapacityChanged changed) {
    grantedProbeCapacities.update(changed);
  }

  boolean hasFreePlaybackProbeUnit() {
    return grantedProbeCapacities.hasFreePlaybackUnit();
  }

  ProbeCapacity probeCapacity() {
    return grantedProbeCapacities.capacity();
  }

  void closeAsReplaced() {
    try {
      commands.abort(Status.ABORTED.withDescription("Worker connection replaced"));
    } catch (RuntimeException _) {
      // The previous call is already dead; the replacement proceeds regardless.
    }
  }

  Optional<ProbeRefusal> tryReserveProbe(UUID attemptId, PendingProbe pending) {
    return grantedProbeCapacities.tryReserve(attemptId, pending);
  }

  void abortAfterProbeTimeout() {
    try {
      commands.abort(Status.DEADLINE_EXCEEDED.withDescription("Probe cancellation timed out"));
    } catch (RuntimeException failure) {
      log.debug("Worker session {} already closed after probe timeout", workerSessionId, failure);
    }
  }
}
