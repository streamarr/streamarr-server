package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.RunningJobAttempt;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntPredicate;
import lombok.NonNull;

record VariantMedia(@NonNull StreamSession session, @NonNull String label, @NonNull Source source) {
  record Source(@NonNull SegmentStore store, @NonNull StreamingProperties properties) {
    VariantMedia of(StreamSession session, String label) {
      return new VariantMedia(session, label, this);
    }

    boolean unadvertised(StreamSession session, String name) {
      return SegmentNames.indexOf(name).stream()
          .anyMatch(index -> !MediaSegmentTimelines.of(session, properties).advertises(index));
    }

    Duration untrackedTimeout() {
      return properties.producerStallThreshold().plus(properties.targetSegmentDuration());
    }
  }

  private static final Duration FORWARD_RELOCATION_GAP = Duration.ofSeconds(24);

  static String firstListed(StreamSession session) {
    return session.getVariants().isEmpty()
        ? StreamSession.defaultVariant()
        : session.getVariants().getFirst().label();
  }

  VariantMedia sibling(String other) {
    return source.of(session, other);
  }

  UUID id() {
    return session.getStreamSessionId();
  }

  StreamSessionRegistration registration() {
    return session.getRegistration();
  }

  Optional<VariantMedia> refresh(RuntimeStreamSessionRegistry registry) {
    return registry
        .find(registration())
        .filter(current -> current.offersVariant(label))
        .map(current -> source.of(current, label));
  }

  RunningJobAttempt runningJobAttempt() {
    return session.runningJobAttempt(label);
  }

  Optional<TranscodeHandle> handle() {
    return session.getVariantHandle(label);
  }

  Optional<TranscodeHandle> current(UUID expected) {
    return handle().filter(handle -> handle.attemptId().equals(expected));
  }

  Duration stallThreshold() {
    return source.properties().producerStallThreshold();
  }

  boolean stored(String name) {
    return source.store().segmentExists(registration(), name);
  }

  boolean unadvertised(String name) {
    return source.unadvertised(session, name);
  }

  int requestedIndex(String name, Optional<SegmentRequest> latest) {
    return SegmentNames.indexOf(name)
        .orElseGet(() -> latest.map(this::currentSegment).orElseGet(session::getCurrentSegment));
  }

  // The latest request positions an initialization request at the next advertised segment
  // only after the requested segment was stored (ADR 0089).
  private int currentSegment(SegmentRequest newest) {
    var index = SegmentNames.indexOf(newest.segmentName()).orElseThrow();
    return stored(newest.segmentName()) && timeline().advertises(index + 1) ? index + 1 : index;
  }

  enum Move {
    NONE,
    RESUME,
    RELOCATE
  }

  Move moveFor(String name) {
    if (stored(name)) {
      return Move.NONE;
    }

    if (session.isSuspended()) {
      return Move.RESUME;
    }

    return attemptToRelocate(name).isPresent() ? Move.RELOCATE : Move.NONE;
  }

  /**
   * A media segment needs the encoder relocated when it lies behind the job attempt's start, or so
   * far ahead of its own output that waiting would stall longer than restarting; segments earlier
   * attempts stored are not that output. A request past the last source segment counts as for it.
   */
  Optional<TranscodeHandle> attemptToRelocate(String segmentName) {
    var requestedIndex = SegmentNames.indexOf(segmentName);
    var handle = session.getVariantHandle(label);
    if (requestedIndex.isEmpty() || handle.isEmpty()) {
      return Optional.empty();
    }

    var startSequenceNumber = handle.get().startSequenceNumber();
    var neededStart = startWithSourceMedia(requestedIndex.getAsInt());
    if (neededStart < startSequenceNumber) {
      return handle;
    }

    var probeIndex = lastIndexBeforeTheRelocationGap(neededStart);
    if (probeIndex < startSequenceNumber
        || (runningJobAttempt().hasStored(probeIndex) && stored(probeIndex))) {
      return Optional.empty();
    }

    return handle;
  }

  private int lastIndexBeforeTheRelocationGap(int neededStart) {
    return timeline().mediaSegmentIndexBefore(neededStart, FORWARD_RELOCATION_GAP);
  }

  /** Whether a job attempt that starts at one segment reaches the other without a relocation. */
  boolean reachesWithoutRelocation(int start, int index) {
    return start <= index && start > lastIndexBeforeTheRelocationGap(startWithSourceMedia(index));
  }

  int startWithSourceMedia(int index) {
    return Math.min(index, session.getLastSegmentWithSourceMedia().orElse(index));
  }

  /** Where the media segment ends, from the start of the media. */
  Duration endOf(String mediaSegmentName) {
    return timeline().mediaSegmentEnd(SegmentNames.indexOf(mediaSegmentName).orElseThrow());
  }

  MediaSegmentTimeline timeline() {
    return MediaSegmentTimelines.of(session, source.properties());
  }

  boolean stored(int index) {
    return source
        .store()
        .segmentExists(
            registration(),
            SegmentNames.storedSegmentName(label, SegmentNames.mediaSegmentName(index)));
  }

  Optional<MediaTimeRange> producedRangeAround(Duration position) {
    var timeline = timeline();
    // Media that runs past its probed duration stores media segments that the playlist never
    // advertises, and the range ends at the last advertised one.
    IntPredicate stored = index -> timeline.advertises(index) && stored(index);
    var holding = timeline.mediaSegmentIndexAt(position);
    if (!stored.test(holding)) {
      return Optional.empty();
    }

    var first = holding;
    while (stored.test(first - 1)) {
      first--;
    }

    var last = holding;
    while (stored.test(last + 1)) {
      last++;
    }

    var start = timeline.mediaSegmentEnd(first).minus(timeline.mediaSegmentDuration(first));
    return Optional.of(new MediaTimeRange(start, timeline.mediaSegmentEnd(last)));
  }

  int firstUnstored(int start) {
    var index = startWithSourceMedia(start);
    while (stored(index)) {
      index++;
    }

    return index;
  }

  // The earliest media segment index below `bound` whose audio rendition segment no job attempt
  // stored, across every delivered rendition, scanned from the job attempt's start. The
  // replacement attempt starts at `bound` or earlier (ADR 0043).
  int includingMissingAudio(int attemptStart, int bound) {
    var streamIndexes = session.getTranscodeDecision().audioRenditionStreamIndexes();
    if (streamIndexes.isEmpty()) {
      return bound;
    }

    var timeline = timeline();
    var index = attemptStart;
    while (index < bound
        && timeline.advertises(index)
        && everyRenditionSegmentStored(streamIndexes, index)) {
      index++;
    }

    return index < bound && timeline.advertises(index) ? index : bound;
  }

  private boolean everyRenditionSegmentStored(List<Integer> streamIndexes, int index) {
    return streamIndexes.stream()
        .allMatch(streamIndex ->
            source
                .store()
                .segmentExists(
                    registration(),
                    SegmentNames.storedAudioRenditionSegmentName(
                        streamIndex, SegmentNames.mediaSegmentName(index))));
  }
}
