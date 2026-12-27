package com.streamarr.server.services.streaming.segment;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.DemuxerSeekTime;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.StreamCopySegments;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.Optional;

/**
 * The one derivation of a media file's segment timeline, shared by the media playlist and every job
 * attempt so both advertise the same segments, ending at {@link StreamSession#getMediaEnd}.
 */
public final class MediaSegmentTimelines {

  private MediaSegmentTimelines() {}

  /** The source and media end constraints used to plan the last advertised segment (ADR 0107). */
  public interface PlannedMedia {
    MediaProbe source();

    Optional<Duration> fixedMediaEnd();

    Duration noLaterThanTheFoundEnd(Duration chosen);
  }

  public static MediaSegmentTimeline.PlainGrid of(
      MediaProbe probe, StreamingProperties properties) {
    return gridEndingAt(probe.mediaEnd(), properties);
  }

  private static MediaSegmentTimeline.PlainGrid gridEndingAt(
      Duration mediaEnd, StreamingProperties properties) {
    return new MediaSegmentTimeline.PlainGrid(mediaEnd, properties.targetSegmentDuration());
  }

  /**
   * A stream copy's segments open at the source keyframes; the transcode decision copies only when
   * they are known and open a segment. An encode's attempts seek to them when known.
   */
  public static MediaSegmentTimeline of(StreamSession session, StreamingProperties properties) {
    return of(
        session.getMediaProbe(),
        gridOf(session, properties),
        session.getTranscodeDecision().transcodeMode());
  }

  /**
   * The segments that a variant's job attempts write. An encoded lower variant beside a copy writes
   * the copy's segments (ADR 0050).
   */
  public static MediaSegmentTimeline of(
      StreamSession session, String variantLabel, StreamingProperties properties) {
    var timeline = of(session, properties);
    if (!(timeline instanceof MediaSegmentTimeline.StreamCopy copy)
        || session.decisionOf(variantLabel).transcodeMode().copiesVideo()) {
      return timeline;
    }

    return new MediaSegmentTimeline.EncodeOnCopyList(
        copy,
        seekingGrid(
            session.getMediaProbe(),
            session.getMediaProbe().keyframes().usablePositions().orElseThrow(),
            gridOf(session, properties)));
  }

  /** The plain grid ending at the session's media end, on which an encode lists its segments. */
  public static MediaSegmentTimeline.PlainGrid gridOf(
      StreamSession session, StreamingProperties properties) {
    return gridEndingAt(session.getMediaEnd(), properties);
  }

  // A copied audio rendition gets no media segment after its last sample, so a copied default
  // rendition ends the stream session as a multiplexed copy does (ADR 0064).
  public static Optional<Duration> endOfCopiedAudioSegment(
      MediaProbe probe, TranscodeDecision decision, StreamingProperties properties) {
    if (decision.defaultTrackAudio().mode() != AudioMode.COPY) {
      return Optional.empty();
    }

    return endOfAudioSegment(probe, decision.transcodeMode(), properties);
  }

  private static Optional<Duration> endOfAudioSegment(
      MediaProbe probe, TranscodeMode mode, StreamingProperties properties) {
    return probe
        .probedSessionAudioEnd()
        .filter(Duration::isPositive)
        .map(audioEnd -> {
          var timeline = of(probe, of(probe, properties), mode);
          return timeline.mediaSegmentEnd(timeline.mediaSegmentIndexAt(audioEnd.minusNanos(1)));
        });
  }

  /**
   * Where the last media segment starts that a session advertises whose video and default track's
   * audio take the mode: the latest start that a job attempt of it can have.
   */
  public static Duration lastMediaSegmentStart(
      PlannedMedia request, TranscodeMode mode, StreamingProperties properties) {
    var probe = request.source();
    var planned = plannedMode(probe, mode, properties);
    var chosenEnd =
        request
            .fixedMediaEnd()
            .or(() -> endOfCopiedSessionAudioSegment(probe, planned, properties))
            .orElseGet(probe::mediaEnd);
    var mediaEnd = request.noLaterThanTheFoundEnd(chosenEnd);
    var timeline = of(probe, gridEndingAt(mediaEnd, properties), planned);
    // The end of the segment before the last one, or zero when there is no such segment.
    return timeline.mediaSegmentEnd(timeline.mediaSegmentCount() - 2);
  }

  // The keyframe check refuses a video copy that has no stream copy timeline, and the session
  // encodes the video instead, so the plan takes the encode's segments.
  private static TranscodeMode plannedMode(
      MediaProbe probe, TranscodeMode mode, StreamingProperties properties) {
    if (streamCopyOf(probe, properties).isPresent()) {
      return mode;
    }

    return switch (mode) {
      case REMUX -> TranscodeMode.VIDEO_TRANSCODE;
      case AUDIO_TRANSCODE -> TranscodeMode.FULL_TRANSCODE;
      case VIDEO_TRANSCODE, FULL_TRANSCODE -> mode;
    };
  }

  // A mode that passes audio through copies the default track, the session's audio track.
  private static Optional<Duration> endOfCopiedSessionAudioSegment(
      MediaProbe probe, TranscodeMode mode, StreamingProperties properties) {
    return switch (mode) {
      case REMUX, VIDEO_TRANSCODE -> endOfAudioSegment(probe, mode, properties);
      case AUDIO_TRANSCODE, FULL_TRANSCODE -> Optional.empty();
    };
  }

  private static MediaSegmentTimeline of(
      MediaProbe probe, MediaSegmentTimeline.PlainGrid grid, TranscodeMode mode) {
    if (!mode.copiesVideo()) {
      return encodeIn(probe, grid);
    }

    return streamCopyIn(probe, grid)
        .orElseThrow(
            () -> new IllegalStateException("A stream copy session needs the source's keyframes"));
  }

  /**
   * Each segment's exact start, which every job attempt of the stream session carries: a stream
   * copy's keyframe ticks, or a plain grid's whole seconds when it merges its final slot. Empty
   * when the session's segments start on the plain grid unmerged (ADR 0037, segment list).
   */
  public static Optional<ExactSegmentStarts> exactSegmentStartsOf(
      StreamSession session, MediaSegmentTimeline timeline) {
    return switch (timeline) {
      case MediaSegmentTimeline.PlainGrid grid -> grid.exactStarts();
      case MediaSegmentTimeline.KeyframeSeekingGrid seekingGrid -> seekingGrid.grid().exactStarts();
      case MediaSegmentTimeline.StreamCopy copy -> copyStartsOf(session, copy);
      case MediaSegmentTimeline.EncodeOnCopyList(var copy, _) -> copyStartsOf(session, copy);
    };
  }

  private static Optional<ExactSegmentStarts> copyStartsOf(
      StreamSession session, MediaSegmentTimeline.StreamCopy copy) {
    return session.getMediaProbe().keyframes().usablePositions().map(copy::exactStartsIn);
  }

  // Without the keyframes, the worker finds the keyframe that an attempt reads from in the source.
  private static MediaSegmentTimeline encodeIn(
      MediaProbe probe, MediaSegmentTimeline.PlainGrid grid) {
    return probe
        .keyframes()
        .usablePositions()
        .<MediaSegmentTimeline>map(positions -> seekingGrid(probe, positions, grid))
        .orElse(grid);
  }

  private static MediaSegmentTimeline.KeyframeSeekingGrid seekingGrid(
      MediaProbe probe, KeyframePositions positions, MediaSegmentTimeline.PlainGrid grid) {
    return new MediaSegmentTimeline.KeyframeSeekingGrid(
        grid, positions, DemuxerSeekTime.of(probe.containerFormat()));
  }

  /**
   * The segments of a stream copy of the source, which open at its keyframes, or empty when the
   * keyframes are not known or the server cannot place them.
   */
  public static Optional<MediaSegmentTimeline.StreamCopy> streamCopyOf(
      MediaProbe probe, StreamingProperties properties) {
    return streamCopyIn(probe, of(probe, properties));
  }

  private static Optional<MediaSegmentTimeline.StreamCopy> streamCopyIn(
      MediaProbe probe, MediaSegmentTimeline.PlainGrid grid) {
    return probe.keyframes().usablePositions().flatMap(positions -> streamCopyOf(positions, grid));
  }

  private static Optional<MediaSegmentTimeline.StreamCopy> streamCopyOf(
      KeyframePositions positions, MediaSegmentTimeline.PlainGrid grid) {
    if (!(KeyframeSegmentBoundaries.forStreamCopy(positions, grid.targetSegmentDurationSeconds())
        instanceof StreamCopySegments.Starts starts)) {
      return Optional.empty();
    }

    return Optional.of(grid.openedAt(positions, starts));
  }
}
