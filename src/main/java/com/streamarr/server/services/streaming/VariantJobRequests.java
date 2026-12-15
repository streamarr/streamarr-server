package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.services.streaming.playlist.MediaSegmentTimelines;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class VariantJobRequests {

  private final Function<StreamSession, MediaSegmentTimeline> timelineOf;
  private final Function<TranscodeDecision, EncoderPreset> presetFor;

  /** Pins the variant's preset before dispatch, even if the worker subsequently refuses the job. */
  TranscodeRequest create(StreamSession session, String variantLabel, int startSequenceNumber) {
    var request = baseRequest(session, variantLabel, startSequenceNumber);
    var preset =
        session.pinEncoderPreset(
            variantLabel, () -> presetFor.apply(session.getTranscodeDecision()));
    request.encoderPreset(preset);

    var variant =
        session.getVariants().stream()
            .filter(candidate -> candidate.label().equals(variantLabel))
            .findFirst();
    if (variant.isPresent()) {
      var frameRate = variant.get().frameRate();
      request.width(variant.get().width());
      request.height(variant.get().height());
      request.bitrate(variant.get().videoBitrate());
      request.outputFrameRate(Optional.of(frameRate));
      return request.build();
    }

    // Only a copy runs without a ladder, and it keeps the displayed source picture.
    var probe = session.getMediaProbe();
    var source = probe.displayedSize();
    request.width(source.width());
    request.height(source.height());
    request.bitrate(probe.bitrate());
    return request.build();
  }

  private TranscodeRequest.TranscodeRequestBuilder baseRequest(
      StreamSession session, String variantLabel, int startSequenceNumber) {
    var timeline = timelineOf.apply(session);
    var readTime = timeline.lastKeyframeReadTime(startSequenceNumber);
    return TranscodeRequest.builder()
        .sessionId(session.getSessionId())
        .variantLabel(variantLabel)
        .pinnedEncoder(session.getPinnedEncoder(variantLabel))
        .sourcePath(session.getSourcePath())
        .keyframeSeekPosition(timeline.keyframeSeekPosition(startSequenceNumber))
        .readFromLastKeyframePresentingAtOrBefore(readTime)
        .videoEnd(readTime.flatMap(_ -> session.getMediaProbe().scannedVideoEnd()))
        .audioStreamEnds(audioStreamEnds(session))
        .exactSegmentStarts(MediaSegmentTimelines.exactSegmentStartsOf(session, timeline))
        .targetSegmentDuration(timeline.targetSegmentDurationSeconds())
        .transcodeDecision(session.getTranscodeDecision())
        .startSequenceNumber(startSequenceNumber)
        .mediaSegmentCount(timeline.mediaSegmentCount())
        .advertisedEnd(advertisedEnd(timeline));
  }

  // The packet-scan end of every audio stream the job delivers — the session's audio and each
  // audio rendition's stream — against which a worker checks whether the stream still has a sample
  // after the attempt's read start (ADR 0094).
  private static List<SourceStreamEnd> audioStreamEnds(StreamSession session) {
    var probe = session.getMediaProbe();
    var decision = session.getTranscodeDecision();
    var delivered = new TreeSet<Integer>();
    decision.audioStreamIndex().ifPresent(delivered::add);
    delivered.addAll(decision.audioRenditionStreamIndexes());
    return delivered.stream().map(probe::scannedStreamEnd).flatMap(Optional::stream).toList();
  }

  // Every encoded stream may hold its last frame or pad with silence up to the last advertised
  // segment's end, so a source that ends early still fills every advertised segment (ADR 0037).
  private static Optional<Duration> advertisedEnd(MediaSegmentTimeline timeline) {
    if (timeline.mediaSegmentCount() == 0) {
      return Optional.empty();
    }

    return Optional.of(timeline.mediaSegmentEnd(timeline.mediaSegmentCount() - 1));
  }
}
