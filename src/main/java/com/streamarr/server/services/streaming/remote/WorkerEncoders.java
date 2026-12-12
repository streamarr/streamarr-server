package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.remote.protocol.RemoteImageSubtitleFormatMapper;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * One worker connection's encoder offers. The connection serializes selection for dispatch with
 * offer changes and withdrawal. Discovery and ranking can read the offers concurrently.
 */
final class WorkerEncoders {

  private final Set<VideoEncodeFeature> burnInFeatures;
  private final Map<String, WorkerVerifiedEncoder> counted;
  private final Map<String, WorkerVerifiedEncoder> software;
  private final Set<String> hardwareFailedFamilies = ConcurrentHashMap.newKeySet();

  WorkerEncoders(@NonNull WorkerCapabilities capabilities) {
    burnInFeatures =
        capabilities.getBurnInSubtitleFormatsList().stream()
            .map(RemoteImageSubtitleFormatMapper::fromProto)
            .flatMap(Optional::stream)
            .map(ImageSubtitleFormat::burnInFeature)
            .collect(Collectors.toUnmodifiableSet());
    counted =
        new ConcurrentHashMap<>(
            byCodecFamily(
                capabilities.getVideoEncodersList(), WorkerEncoders::isCountedForEncodes));
    software =
        byCodecFamily(
            capabilities.getSoftwareVideoEncodersList(),
            encoder -> encoder.backend().kind() == EncoderBackend.Kind.SOFTWARE);
  }

  private Map<String, WorkerVerifiedEncoder> byCodecFamily(
      List<WorkerVerifiedVideoEncoder> encoders, Predicate<WorkerVerifiedEncoder> kept) {
    return encoders.stream()
        .map(RemoteEncoderBackendMapper::workerVerifiedEncoder)
        .flatMap(Optional::stream)
        .filter(kept)
        .map(encoder -> encoder.withWorkerFeatures(burnInFeatures))
        .collect(
            Collectors.toUnmodifiableMap(
                encoder -> encoder.backend().codecFamily(), Function.identity()));
  }

  private static boolean isCountedForEncodes(WorkerVerifiedEncoder encoder) {
    return encoder.backend().kind() == EncoderBackend.Kind.SOFTWARE || encoder.keyframeVerified();
  }

  Set<String> verifiedCodecFamilies() {
    return Set.copyOf(counted.keySet());
  }

  void addToInventory(
      @NonNull List<WorkerVerifiedEncoder> advertisedOffers,
      @NonNull List<WorkerVerifiedEncoder> softwareOffers) {
    counted.values().forEach(advertisedOffers::add);
    software.values().forEach(softwareOffers::add);
  }

  static boolean encodesVideo(@NonNull TranscodeDecision decision) {
    return decision.getMode() == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE
        || decision.getMode() == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE;
  }

  boolean comesFirstFor(@NonNull TranscodeDecision decision) {
    if (decision.getVideo().getSoftwareEncoder()) {
      return RemoteEncoderBackendMapper.videoCodecFamilyName(decision.getVideo().getCodecFamily())
          .filter(hardwareFailedFamilies::contains)
          .isPresent();
    }

    return encodesVideo(decision)
        && encoderFor(decision).filter(WorkerEncoders::isHardware).isPresent();
  }

  boolean matchesPin(@NonNull Optional<WorkerVerifiedEncoder> pin) {
    return pin.isEmpty() || advertisedEncoder(pin.get()).isPresent();
  }

  // Test the current offer's features, but keep the original pin for the handle and for
  // withdrawing a mismatched encoder after a start report.
  Optional<WorkerVerifiedEncoder> choose(
      @NonNull TranscodeDecision decision, @NonNull Optional<WorkerVerifiedEncoder> pin) {
    var offer = pin.isPresent() ? advertisedEncoder(pin.get()) : encoderFor(decision);
    return offer
        .filter(
            encoder ->
                encoder
                    .encodeFeatures()
                    .containsAll(RemoteVideoEncodeRequirements.features(decision)))
        .map(pin::orElse);
  }

  private Optional<WorkerVerifiedEncoder> encoderFor(TranscodeDecision decision) {
    var offers = decision.getVideo().getSoftwareEncoder() ? software : counted;
    return RemoteEncoderBackendMapper.videoCodecFamilyName(decision.getVideo().getCodecFamily())
        .map(offers::get);
  }

  // Closed GOPs require matching keyframe verification across attempts. The software offer from
  // registration stays available to a pinned continuation even after hardware returns (ADR 0100).
  private Optional<WorkerVerifiedEncoder> advertisedEncoder(WorkerVerifiedEncoder pin) {
    var family = pin.backend().codecFamily();
    return Stream.of(counted.get(family), software.get(family))
        .filter(Objects::nonNull)
        .filter(encoder -> encoder.backend().equals(pin.backend()))
        .filter(encoder -> encoder.keyframeVerified() == pin.keyframeVerified())
        .findFirst();
  }

  void replaceCounted(@NonNull List<WorkerVerifiedVideoEncoder> offers) {
    var replacement = byCodecFamily(offers, WorkerEncoders::isCountedForEncodes);
    // Concurrent readers must never lose sight of a family that remains available.
    counted.keySet().retainAll(replacement.keySet());
    counted.putAll(replacement);
    hardwareFailedFamilies.removeIf(
        family ->
            Optional.ofNullable(replacement.get(family))
                .filter(WorkerEncoders::isHardware)
                .isPresent());
  }

  private static boolean isHardware(WorkerVerifiedEncoder encoder) {
    return encoder.backend().kind() == EncoderBackend.Kind.HARDWARE;
  }

  void recordHardwareFailure(@NonNull VideoCodecFamily family) {
    RemoteEncoderBackendMapper.videoCodecFamilyName(family).ifPresent(hardwareFailedFamilies::add);
  }

  boolean withdraw(@NonNull WorkerVerifiedEncoder encoder) {
    return counted.remove(encoder.backend().codecFamily(), encoder);
  }

  // If hardware disappears before the worker reads the job, the worker runs it on its registered
  // software encoder of the same family (ADR 0044).
  boolean isSoftwareEncoderInPlaceOf(
      @NonNull EncoderBackend reported, @NonNull EncoderBackend pinned) {
    return pinned.kind() == EncoderBackend.Kind.HARDWARE
        && Optional.ofNullable(software.get(pinned.codecFamily()))
            .filter(encoder -> encoder.backend().equals(reported))
            .isPresent();
  }
}
