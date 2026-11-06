package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.RemoteVideoCopyRequirements.copiesVideo;
import static com.streamarr.server.services.streaming.remote.WorkerEncoders.encodesVideo;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.SourceStreamWithoutSamples;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeExecution;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoMode;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * A live attempt's failure, shared by the state that wakes waiters and the subsequent publication.
 */
sealed interface JobFailure {

  enum Recovery implements JobFailure {
    RETRY,
    COPY_CAP_REACHED,
    ENCODE_CAP_REACHED,
    HARDWARE_ENCODER_FAILED
  }

  sealed interface Terminal extends JobFailure {
    TranscodeFailure reason();
  }

  record General(@NonNull TranscodeFailure reason) implements Terminal {}

  @RequiredArgsConstructor
  enum Copy implements Terminal {
    OUTPUT_MISMATCH(TranscodeFailure.OUTPUT_MISMATCH),
    DOLBY_VISION_CONVERSION_FAILED(TranscodeFailure.DOLBY_VISION_CONVERSION_FAILED);

    private final TranscodeFailure reason;

    @Override
    public TranscodeFailure reason() {
      return reason;
    }
  }

  record MissingSamples(
      @NonNull Set<Integer> streamIndexes, boolean namesCopiedVideoOrMultiplexedTrack)
      implements Terminal {
    public MissingSamples {
      streamIndexes = Set.copyOf(streamIndexes);
    }

    @Override
    public TranscodeFailure reason() {
      return TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES;
    }
  }

  static JobFailure classify(@NonNull VariantJob job, @NonNull JobAttemptFailed failed) {
    var decision = job.getDecision();
    return switch (failed.getFailure()) {
      case JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH -> byVideoMode(decision, Copy.OUTPUT_MISMATCH);
      case JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED ->
          byVideoMode(decision, Copy.DOLBY_VISION_CONVERSION_FAILED);
      case JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION ->
          new General(TranscodeFailure.INVALID_SPECIFICATION);
      case JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE ->
          new General(TranscodeFailure.FIRST_SEGMENT_OPENED_LATE);
      case JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED -> segmentCapFailure(job);
      case JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED -> copyCapFailure(decision);
      case JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED -> Recovery.ENCODE_CAP_REACHED;
      case JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED -> hardwareFailure(decision);
      case JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES -> missingSamples(decision, failed);
      case JOB_ATTEMPT_FAILURE_UNSPECIFIED,
          JOB_ATTEMPT_FAILURE_SOURCE_UNAVAILABLE,
          JOB_ATTEMPT_FAILURE_STARTUP_FAILED,
          JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED,
          UNRECOGNIZED ->
          Recovery.RETRY;
    };
  }

  private static Terminal byVideoMode(TranscodeDecision decision, Copy failure) {
    return copiesVideo(decision) ? failure : new General(failure.reason());
  }

  // A copy, and each encoded lower variant beside it (ADR 0050), repeats the same keyframe-merged
  // cuts. An encode on the plain grid keeps ordinary recovery even when the grid's last two slots
  // merge (ADR 0037).
  private static JobFailure segmentCapFailure(VariantJob job) {
    return copiesVideo(job.getDecision()) || listsKeyframeTicks(job)
        ? new General(TranscodeFailure.SEGMENT_CAP_EXCEEDED)
        : Recovery.RETRY;
  }

  // A merged plain grid lists segment N at N periods in the time base 1/1. Any other list counts a
  // copy's keyframe ticks, even in a 1/1 keyframe time base.
  private static boolean listsKeyframeTicks(VariantJob job) {
    var execution = job.getExecution();
    return execution.getSegmentStartTicksCount() > 0 && !listsThePlainGrid(execution);
  }

  private static boolean listsThePlainGrid(TranscodeExecution execution) {
    var timeBase = execution.getSegmentStartTimeBase();
    if (timeBase.getNumerator() != 1 || timeBase.getDenominator() != 1) {
      return false;
    }

    long period = execution.getTargetSegmentDurationSeconds();
    var ticks = execution.getSegmentStartTicksList();
    return IntStream.range(0, ticks.size()).allMatch(index -> ticks.get(index) == index * period);
  }

  private static Recovery copyCapFailure(TranscodeDecision decision) {
    return copiesVideo(decision) ? Recovery.COPY_CAP_REACHED : Recovery.RETRY;
  }

  private static Recovery hardwareFailure(TranscodeDecision decision) {
    return encodesVideo(decision) && !decision.getVideo().getSoftwareEncoder()
        ? Recovery.HARDWARE_ENCODER_FAILED
        : Recovery.RETRY;
  }

  // A copied stream repeats the failure. Recovery needs all the named streams, including those
  // the worker encoded, and treats a copied rendition separately from multiplexed tracks (ADR
  // 0094).
  private static JobFailure missingSamples(TranscodeDecision decision, JobAttemptFailed failed) {
    var named =
        failed.getStreamsWithoutSamplesList().stream()
            .filter(SourceStreamWithoutSamples::hasStreamIndex)
            .map(SourceStreamWithoutSamples::getStreamIndex)
            .collect(Collectors.toUnmodifiableSet());
    var videoOrMultiplexed =
        named.stream()
            .anyMatch(index ->
                copiesVideoStream(decision, index) || copiesMultiplexedAudio(decision, index));
    if (!videoOrMultiplexed
        && named.stream().noneMatch(index -> copiesAudioRendition(decision, index))) {
      return Recovery.RETRY;
    }

    return new MissingSamples(named, videoOrMultiplexed);
  }

  private static boolean copiesVideoStream(TranscodeDecision decision, int streamIndex) {
    return decision.hasVideo()
        && decision.getVideo().getMode() == VideoMode.VIDEO_MODE_COPY
        && decision.getVideo().hasStreamIndex()
        && decision.getVideo().getStreamIndex() == streamIndex;
  }

  private static boolean copiesMultiplexedAudio(TranscodeDecision decision, int streamIndex) {
    return decision.hasAudio()
        && decision.getAudio().getMode() == AudioMode.AUDIO_MODE_COPY
        && decision.getAudio().hasStreamIndex()
        && decision.getAudio().getStreamIndex() == streamIndex;
  }

  private static boolean copiesAudioRendition(TranscodeDecision decision, int streamIndex) {
    if (!decision.hasAudioRenditions()) {
      return false;
    }

    return Optional.ofNullable(
            decision.getAudioRenditions().getRenditionsByStreamIndexMap().get(streamIndex))
        .map(rendition -> rendition.getDecision().getMode() == AudioMode.AUDIO_MODE_COPY)
        .orElse(false);
  }
}
