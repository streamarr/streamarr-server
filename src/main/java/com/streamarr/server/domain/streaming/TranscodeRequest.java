package com.streamarr.server.domain.streaming;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder(toBuilder = true)
public record TranscodeRequest(
    @NonNull StreamSessionRegistration registration,
    UUID attemptId,
    @NonNull Path sourcePath,
    @NonNull Optional<Duration> keyframeSeekPosition,
    @NonNull Optional<Duration> readFromLastKeyframePresentingAtOrBefore,
    @NonNull Optional<Duration> videoEnd,
    @NonNull List<SourceStreamEnd> audioStreamEnds,
    @NonNull Optional<ExactSegmentStarts> exactSegmentStarts,
    int targetSegmentDuration,
    @NonNull Optional<Fraction> outputFrameRate,
    @NonNull TranscodeDecision transcodeDecision,
    int width,
    int height,
    long bitrate,
    String variantLabel,
    int startSequenceNumber,
    int mediaSegmentCount,
    @NonNull Optional<EncoderPreset> encoderPreset,
    @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder,
    @NonNull Optional<Duration> advertisedEnd,
    @NonNull JobAttemptDescriber describer,
    // A full worker may stop a left variant to run the job attempt (ADR 0089).
    boolean mayStopLeftVariant) {

  /**
   * Seek fields follow ADR 0095 and are absent at segment 0; {@code exactSegmentStarts} holds the
   * segment list of ADR 0093, and an encode holds and pads up to {@code advertisedEnd} (ADR 0094).
   * {@code videoEnd} and {@code audioStreamEnds} are packet-scan ends, not header or attempt ends.
   */
  public TranscodeRequest {
    audioStreamEnds = List.copyOf(audioStreamEnds);
    if (variantLabel == null) {
      variantLabel = StreamSession.defaultVariant();
    }

    if (outputFrameRate.isEmpty()) {
      outputFrameRate = sourceOutputFrameRate(transcodeDecision);
    }

    // The id of the first job attempt. A start that moves on from a lost worker mints another, so
    // the TranscodeHandle and stop/replace fencing carry the id that the start returns.
    if (attemptId == null) {
      attemptId = UUID.randomUUID();
    }
  }

  /**
   * The codec profile, tier, level and codec string that the attempt forces when it encodes the
   * video; empty for a stream copy.
   */
  public Optional<VideoEncodeDecision> videoEncodeDecision() {
    if (transcodeDecision.transcodeMode().copiesVideo()) {
      return Optional.empty();
    }

    return Optional.of(
        VideoEncodeDecision.of(
            EncodedVideoOutput.builder()
                .codecFamily(transcodeDecision.videoCodecFamily())
                .width(width)
                .height(height)
                .probedFrameRate(outputFrameRate)
                .bitrate(bitrate)
                .format(transcodeDecision.videoEncodeFormat())
                .build()));
  }

  private static Optional<Fraction> sourceOutputFrameRate(TranscodeDecision decision) {
    if (decision.transcodeMode().copiesVideo()) {
      return Optional.empty();
    }

    return decision.outputFrameRate();
  }

  // Lombok skips its own builder() because this one exists.
  public static TranscodeRequestBuilder builder() {
    return new TranscodeRequestBuilder()
        .keyframeSeekPosition(Optional.empty())
        .readFromLastKeyframePresentingAtOrBefore(Optional.empty())
        .videoEnd(Optional.empty())
        .audioStreamEnds(List.of())
        .exactSegmentStarts(Optional.empty())
        .outputFrameRate(Optional.empty())
        .encoderPreset(Optional.empty())
        .pinnedEncoder(Optional.empty())
        .advertisedEnd(Optional.empty())
        .describer(JobAttemptDescriber.SILENT);
  }
}
