package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class VariantJobRequests {

  private final StreamingProperties properties;

  /** Every job attempt of a variant runs the encoder that its stream session chose at start. */
  TranscodeRequest.TranscodeRequestBuilder create(
      StreamSession session, String variantLabel, int startSequenceNumber) {
    var request = baseRequest(session, variantLabel, startSequenceNumber);
    var chosen = session.getVariantEncoder(variantLabel);
    request.pinnedEncoder(chosen.map(VariantEncoder::encoder));
    request.encoderPreset(chosen.map(VariantEncoder::preset));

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
      return request;
    }

    // Only a copy runs outside the ladder, and it keeps the displayed source picture.
    var probe = session.getMediaProbe();
    var source = probe.displayedSize();
    request.width(source.width());
    request.height(source.height());
    request.bitrate(probe.bitrate());
    return request;
  }

  private TranscodeRequest.TranscodeRequestBuilder baseRequest(
      StreamSession session, String variantLabel, int startSequenceNumber) {
    var timeline = MediaSegmentTimelines.of(session, variantLabel, properties);
    var readTime = timeline.lastKeyframeReadTime(startSequenceNumber);
    return TranscodeRequest.builder()
        .registration(session.getRegistration())
        .variantLabel(variantLabel)
        .sourcePath(session.getSourcePath())
        .keyframeSeekPosition(timeline.keyframeSeekPosition(startSequenceNumber))
        .readFromLastKeyframePresentingAtOrBefore(readTime)
        .videoEnd(readTime.flatMap(_ -> session.getMediaProbe().scannedVideoEnd()))
        .audioStreamEnds(audioStreamEnds(session))
        .exactSegmentStarts(MediaSegmentTimelines.exactSegmentStartsOf(session, timeline))
        .targetSegmentDuration(timeline.targetSegmentDurationSeconds())
        .transcodeDecision(session.decisionOf(variantLabel))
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
