package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioSteps;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import java.util.function.ToLongFunction;
import lombok.Builder;
import lombok.NonNull;

/**
 * What an encode's ladder is built from. The audio step the ladder takes is part of every variant's
 * cost, because every variant shares the one audio rendition (ADR 0043). {@code stepCost} gives
 * each step's cost beside the video (ADR 0050).
 */
@Builder
public record QualityLadderRequest(
    @NonNull MediaProbe probe,
    @NonNull ViewerLimits viewerLimits,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull EncodeCodecProfile codecProfile,
    @NonNull Fraction frameRate,
    @NonNull AudioSteps audioSteps,
    @NonNull EncodeFormat encodeFormat,
    @NonNull ToLongFunction<AudioDecision> stepCost) {

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class QualityLadderRequestBuilder {
    private EncodeFormat encodeFormat = EncodeFormat.SDR_8_BIT;
  }
}
