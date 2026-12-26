package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.TimelineReport;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;

/**
 * What places the viewer of one stream session: the media that its player has requested since the
 * latest seek, and the player's last report. The monitor of {@link DescribedStreamSession} guards
 * it.
 */
final class ViewerEvidence {

  /** A viewer further behind than this has sought back, or is behind what a worker believes. */
  static final Duration BEHIND_LIMIT = Duration.ofSeconds(8);

  // Clients report their timeline every 10 s of playback; a playing viewer's report older than
  // three intervals is too sparse to place the viewer.
  private static final Duration FRESH_REPORT = Duration.ofSeconds(30);

  // Video under the empty index and each audio rendition under its own, because a player requests
  // each of them at its own pace.
  private final Map<OptionalInt, Requested> furthestRequested = new HashMap<>();
  private Optional<TimelineReport> latestReport = Optional.empty();
  private Instant latestSeek = Instant.MIN;

  private record Requested(Duration end, long newestArrival) {}

  // A player that changes its audio track fetches earlier audio again, so only video shows that the
  // viewer has sought back.
  void requested(SegmentRequest request, Duration end, Instant now) {
    var furthest = furthestRequested.get(request.audioRenditionStreamIndex());
    if (furthest != null
        && !request.isAudioRendition()
        && furthest.end().minus(end).compareTo(BEHIND_LIMIT) > 0) {
      moveBack(request, end, now);
      return;
    }

    var furtherEnd = furthest == null || furthest.end().compareTo(end) < 0 ? end : furthest.end();
    furthestRequested.put(
        request.audioRenditionStreamIndex(), new Requested(furtherEnd, request.arrival()));
  }

  /** A relocation for the request starts. A newer request has placed the viewer after it. */
  void seekStarted(SegmentRequest starting, Duration end, Instant now) {
    var furthest = furthestRequested.get(starting.audioRenditionStreamIndex());
    if (furthest != null && furthest.newestArrival() > starting.arrival()) {
      latestSeek = now;
      return;
    }

    moveBack(starting, end, now);
  }

  // The video request of a seek comes with the audio requests of the same seek, so the audio that
  // the player requested before it says nothing any more.
  private void moveBack(SegmentRequest request, Duration end, Instant now) {
    if (!request.isAudioRendition()) {
      furthestRequested.clear();
    }

    furthestRequested.put(
        request.audioRenditionStreamIndex(), new Requested(end, request.arrival()));
    latestSeek = now;
  }

  void reported(TimelineReport report) {
    latestReport = Optional.of(report);
  }

  /** Empty until the player has requested media or reported its position. */
  Optional<ViewerPosition> position(Instant now) {
    var requested = furthestRequested.values().stream().map(Requested::end);
    return Stream.concat(requested, reportedPosition(now).stream())
        .max(Duration::compareTo)
        .map(mediaTime -> new ViewerPosition(mediaTime, advances()));
  }

  // A player that has reported nothing yet starts to play as soon as it has media.
  private boolean advances() {
    return latestReport.filter(report -> report.state() != PlaybackState.PLAYING).isEmpty();
  }

  private Optional<Duration> reportedPosition(Instant now) {
    return latestReport
        .filter(report -> report.reportedAt().isAfter(latestSeek))
        .flatMap(report -> reportedPosition(report, now));
  }

  private static Optional<Duration> reportedPosition(TimelineReport report, Instant now) {
    var reported = Duration.ofSeconds(report.positionSeconds());
    var age = Duration.between(report.reportedAt(), now);
    return switch (report.state()) {
      case PLAYING ->
          Optional.of(reported.plus(age)).filter(_ -> !age.minus(FRESH_REPORT).isPositive());
      case PAUSED -> Optional.of(reported);
      case STOPPED -> Optional.empty();
    };
  }
}
