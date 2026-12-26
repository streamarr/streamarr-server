package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a transcode decision reads. Busy workers count in {@code videoCopySupport} and {@code
 * verifiedVideoEncoders}, not in {@code videoEncoders}; {@code softwareContinuation} names the only
 * family the decision may encode, in software, after a hardware encoder failed (ADR 0100).
 */
@Builder(toBuilder = true)
public record TranscodeDecisionRequest(
    @NonNull MediaProbe source,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull Set<String> encodableVideoCodecFamilies,
    @NonNull Set<String> hardwareEncodableVideoCodecFamilies,
    @NonNull Set<String> verifiedVideoCodecFamilies,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull Set<String> excludedEncodeCodecFamilies,
    @NonNull Set<EncodeFormat> excludedEncodeFormats,
    @NonNull Set<String> excludedHardwareEncodeCodecFamilies,
    // The failed lower variant's encode, which no encode in place of its copy repeats (ADR 0086).
    @NonNull Optional<LowerVariantEncode> failedLowerVariant,
    @NonNull ViewerLimits viewerLimits,
    @NonNull List<WorkerVideoCopySupport> videoCopySupport,
    @NonNull List<WorkerVerifiedEncoder> videoEncoders,
    @NonNull List<WorkerVerifiedEncoder> verifiedVideoEncoders,
    @NonNull List<DecisionReason> directPlayRefusals,
    // Why the server encodes a video that it could copy. It rules out every copy.
    @NonNull Optional<DecisionReason> copyRefusal,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    @NonNull Optional<Duration> fixedMediaEnd,
    @NonNull Optional<Duration> foundMediaEnd,
    @NonNull Set<Integer> streamsEndingEarly,
    // A lower variant beside its copy failed, so the copy is listed alone (ADR 0086).
    boolean withoutLowerVariants,
    boolean audioRenditionsDeliverable,
    @NonNull Optional<AudioRendition> chosenRendition,
    @NonNull Optional<StreamInfo> selectedSubtitle)
    implements MediaSegmentTimelines.PlannedMedia {

  public TranscodeDecisionRequest {
    // A codec family that a worker with a free slot encodes has a worker-verified encoder.
    verifiedVideoCodecFamilies =
        Stream.concat(verifiedVideoCodecFamilies.stream(), encodableVideoCodecFamilies.stream())
            .collect(Collectors.toUnmodifiableSet());
    hardwareEncodableVideoCodecFamilies = Set.copyOf(hardwareEncodableVideoCodecFamilies);
    excludedEncodeCodecFamilies = Set.copyOf(excludedEncodeCodecFamilies);
    excludedEncodeFormats = Set.copyOf(excludedEncodeFormats);
    excludedHardwareEncodeCodecFamilies = Set.copyOf(excludedHardwareEncodeCodecFamilies);
    streamsEndingEarly = Set.copyOf(streamsEndingEarly);
    videoCopySupport = List.copyOf(videoCopySupport);
    videoEncoders = List.copyOf(videoEncoders);
    // An encoder of a worker with a free slot is a verified encoder.
    verifiedVideoEncoders =
        Stream.concat(verifiedVideoEncoders.stream(), videoEncoders.stream()).distinct().toList();
    directPlayRefusals = List.copyOf(directPlayRefusals);
  }

  /** The media end that {@code chosen} gives, no later than where every source stream ended. */
  @Override
  public Duration noLaterThanTheFoundEnd(@NonNull Duration chosen) {
    return foundMediaEnd.filter(found -> found.compareTo(chosen) < 0).orElse(chosen);
  }

  /**
   * Whether an encode of {@code codecFamily} runs on a software encoder of it: every encode of a
   * software continuation's family, and of a family whose hardware encoder failed (ADR 0100).
   */
  public boolean encodesInSoftware(@NonNull String codecFamily) {
    return softwareContinuation.map(SoftwareContinuation::codecFamily).stream()
            .anyMatch(codecFamily::equals)
        || excludedHardwareEncodeCodecFamilies.contains(codecFamily);
  }

  /**
   * Whether an encode in {@code codecFamily} may plan {@code format}: no failure keeps the format
   * out, and a software continuation keeps the failed encode's range in it (ADR 0100). The caller
   * leaves out the codec families that may not encode at all.
   */
  public boolean mayEncode(@NonNull String codecFamily, @NonNull EncodeFormat format) {
    return !excludedEncodeFormats.contains(format)
        && !repeatsTheFailedLowerVariant(codecFamily, format)
        && softwareContinuation.map(continuation -> continuation.mayEncode(format)).orElse(true);
  }

  private boolean repeatsTheFailedLowerVariant(String codecFamily, EncodeFormat format) {
    return failedLowerVariant
        .filter(failed -> failed.codecProfile().codecFamilyName().equals(codecFamily))
        .filter(failed -> failed.format().equals(format))
        .isPresent();
  }

  /**
   * This request with a software encoder of every encode feature for each held codec family that
   * lists none: the encoder that a refusal for lack of capacity waits for (ADR 0100).
   */
  public TranscodeDecisionRequest withTheAwaitedSoftwareEncoders() {
    var awaited =
        excludedHardwareEncodeCodecFamilies.stream()
            .filter(family ->
                verifiedVideoEncoders.stream()
                    .noneMatch(encoder -> encoder.backend().codecFamily().equals(family)))
            .map(TranscodeDecisionRequest::aSoftwareEncoderOfEveryFeature)
            .toList();
    return toBuilder()
        .verifiedVideoCodecFamilies(
            Stream.concat(
                    verifiedVideoCodecFamilies.stream(),
                    awaited.stream().map(encoder -> encoder.backend().codecFamily()))
                .collect(Collectors.toUnmodifiableSet()))
        .verifiedVideoEncoders(
            Stream.concat(verifiedVideoEncoders.stream(), awaited.stream()).toList())
        .build();
  }

  private static WorkerVerifiedEncoder aSoftwareEncoderOfEveryFeature(String codecFamily) {
    return WorkerVerifiedEncoder.builder()
        .backend(
            EncoderBackend.builder()
                .codecFamily(codecFamily)
                .encoder(codecFamily)
                .kind(EncoderBackend.Kind.SOFTWARE)
                .build())
        .keyframeVerified(true)
        .encodeFeatures(EnumSet.allOf(VideoEncodeFeature.class))
        .build();
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings("java:S9438")
  public static class TranscodeDecisionRequestBuilder {
    private Set<String> hardwareEncodableVideoCodecFamilies = Set.of();
    private Set<String> verifiedVideoCodecFamilies = Set.of();
    private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
    private Set<String> excludedEncodeCodecFamilies = Set.of();
    private Set<EncodeFormat> excludedEncodeFormats = Set.of();
    private Set<String> excludedHardwareEncodeCodecFamilies = Set.of();
    private Optional<LowerVariantEncode> failedLowerVariant = Optional.empty();
    private ViewerLimits viewerLimits = ViewerLimits.none();
    private List<WorkerVideoCopySupport> videoCopySupport = List.of();
    private List<WorkerVerifiedEncoder> videoEncoders = List.of();
    private List<WorkerVerifiedEncoder> verifiedVideoEncoders = List.of();
    private List<DecisionReason> directPlayRefusals = List.of();
    private Optional<DecisionReason> copyRefusal = Optional.empty();
    private Optional<SoftwareContinuation> softwareContinuation = Optional.empty();
    private Optional<StreamInfo> selectedSubtitle = Optional.empty();
    private Optional<AudioRendition> chosenRendition = Optional.empty();
    private Optional<Duration> fixedMediaEnd = Optional.empty();
    private Optional<Duration> foundMediaEnd = Optional.empty();
    private Set<Integer> streamsEndingEarly = Set.of();

    public TranscodeDecisionRequest build() {
      return new TranscodeDecisionRequest(
          source,
          capabilityDeclaration,
          encodableVideoCodecFamilies,
          hardwareEncodableVideoCodecFamilies,
          verifiedVideoCodecFamilies,
          videoFormatConstraint,
          excludedEncodeCodecFamilies,
          excludedEncodeFormats,
          excludedHardwareEncodeCodecFamilies,
          failedLowerVariant,
          viewerLimits,
          videoCopySupport,
          videoEncoders,
          verifiedVideoEncoders,
          directPlayRefusals,
          copyRefusal,
          softwareContinuation,
          fixedMediaEnd,
          foundMediaEnd,
          streamsEndingEarly,
          withoutLowerVariants,
          audioRenditionsDeliverable,
          chosenRendition,
          selectedSubtitle);
    }
  }
}
