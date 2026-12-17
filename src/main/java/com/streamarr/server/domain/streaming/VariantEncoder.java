package com.streamarr.server.domain.streaming;

import lombok.Builder;
import lombok.NonNull;

/**
 * The worker-verified encoder and the encoder preset that every job attempt of an encoded variant
 * runs. The server chooses both when the variant's stream session starts (ADR 0098).
 */
@Builder
public record VariantEncoder(
    @NonNull WorkerVerifiedEncoder encoder, @NonNull EncoderPreset preset) {}
