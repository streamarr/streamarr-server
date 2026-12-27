package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionRequest;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The caller reserves the registration before a worker can report a startup failure. {@code
 * fixedMediaEnd} keeps an earlier format attempt's end (ADR 0064). No media end lies past {@code
 * foundMediaEnd}, where a copy found that every source stream ended (ADR 0107).
 */
@Builder
public record CreateStreamSessionCommand(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID playbackSessionId,
    @NonNull UUID mediaFileId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull StreamingOptions options,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull NetworkRoute networkRoute,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull Set<String> excludedEncodeCodecFamilies,
    @NonNull Set<EncodeFormat> excludedEncodeFormats,
    @NonNull Set<String> excludedHardwareEncodeCodecFamilies,
    @NonNull Optional<Duration> startPosition,
    @NonNull Optional<Duration> fixedMediaEnd,
    @NonNull Optional<Duration> foundMediaEnd,
    @NonNull OptionalInt audioTrackPosition,
    @NonNull Optional<AudioRendition> chosenRendition,
    @NonNull SubtitleTrackChoice subtitleTrackChoice,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    @NonNull Set<Integer> streamsEndingEarly,
    // Why the encode that it continues in software had replaced a copy, if it had (ADR 0104).
    @NonNull Optional<UploadBudgetCause> uploadBudgetCause,
    // An encode that replaced a copy failed, so this copy plays alone, whatever the budget (ADR
    // 0104).
    boolean copyPlaysOverTheUploadBudget,
    // The encode that failed in a lower variant beside its copy, now listed alone (ADR 0086).
    @NonNull Optional<LowerVariantEncode> failedLowerVariant) {
  public CreateStreamSessionCommand {
    excludedEncodeCodecFamilies = Set.copyOf(excludedEncodeCodecFamilies);
    excludedEncodeFormats = Set.copyOf(excludedEncodeFormats);
    excludedHardwareEncodeCodecFamilies = Set.copyOf(excludedHardwareEncodeCodecFamilies);
    streamsEndingEarly = Set.copyOf(streamsEndingEarly);
  }

  public TranscodeDecisionRequest.TranscodeDecisionRequestBuilder decisionFor(
      @NonNull MediaProbe probe, @NonNull List<WorkerVerifiedCodecFamilies> workers) {
    return TranscodeDecisionRequest.builder()
        .source(probe)
        .capabilityDeclaration(capabilityDeclaration)
        .videoFormatConstraint(videoFormatConstraint)
        .excludedEncodeCodecFamilies(excludedEncodeCodecFamilies)
        .excludedEncodeFormats(excludedEncodeFormats)
        .excludedHardwareEncodeCodecFamilies(excludedHardwareEncodeCodecFamilies)
        .verifiedVideoCodecFamilies(WorkerVerifiedCodecFamilies.codecFamiliesOfAny(workers))
        .viewerLimits(ViewerLimits.of(options))
        .chosenRendition(
            chosenRendition.filter(rendition ->
                probe
                    .sessionAudioStream()
                    .filter(track -> track.index() == rendition.streamIndex())
                    .isPresent()))
        .softwareContinuation(softwareContinuation)
        .fixedMediaEnd(fixedMediaEnd)
        .foundMediaEnd(foundMediaEnd)
        .streamsEndingEarly(streamsEndingEarly)
        .withoutLowerVariants(withoutLowerVariants());
  }

  /**
   * Whether a copy is listed alone: a lower variant beside it failed (ADR 0086), or it plays over
   * the upload budget, which would leave it out beside lower variants (ADR 0104).
   */
  public boolean withoutLowerVariants() {
    return failedLowerVariant.isPresent() || copyPlaysOverTheUploadBudget;
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings("java:S9438")
  public static class CreateStreamSessionCommandBuilder {
    private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
    private Set<String> excludedEncodeCodecFamilies = Set.of();
    private Set<EncodeFormat> excludedEncodeFormats = Set.of();
    private Set<String> excludedHardwareEncodeCodecFamilies = Set.of();
    private Optional<Duration> startPosition = Optional.empty();
    private Optional<Duration> fixedMediaEnd = Optional.empty();
    private Optional<Duration> foundMediaEnd = Optional.empty();
    private OptionalInt audioTrackPosition = OptionalInt.empty();
    private Optional<AudioRendition> chosenRendition = Optional.empty();
    private SubtitleTrackChoice subtitleTrackChoice = new SubtitleTrackChoice.LanguagePreferences();
    private Optional<SoftwareContinuation> softwareContinuation = Optional.empty();
    private Set<Integer> streamsEndingEarly = Set.of();
    private Optional<UploadBudgetCause> uploadBudgetCause = Optional.empty();
    private boolean copyPlaysOverTheUploadBudget;
    private Optional<LowerVariantEncode> failedLowerVariant = Optional.empty();

    public CreateStreamSessionCommand build() {
      return new CreateStreamSessionCommand(
          registration,
          playbackSessionId,
          mediaFileId,
          identity,
          options,
          capabilityDeclaration,
          networkRoute,
          videoFormatConstraint,
          excludedEncodeCodecFamilies,
          excludedEncodeFormats,
          excludedHardwareEncodeCodecFamilies,
          startPosition,
          fixedMediaEnd,
          foundMediaEnd,
          audioTrackPosition,
          chosenRendition,
          subtitleTrackChoice,
          softwareContinuation,
          streamsEndingEarly,
          uploadBudgetCause,
          copyPlaysOverTheUploadBudget,
          failedLowerVariant);
    }
  }
}
