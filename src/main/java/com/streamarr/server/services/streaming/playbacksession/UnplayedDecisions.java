package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The positions, in a playback session's decisions, of the stream sessions that failed switches
 * started. None of them stored a media segment, so what they decided never played (ADR 0106).
 */
record UnplayedDecisions(@NonNull Set<Integer> positions) {

  UnplayedDecisions {
    if (positions.stream().anyMatch(position -> position < 0)) {
      throw new IllegalArgumentException("A decision's position cannot be negative");
    }

    positions = Set.copyOf(positions);
  }

  static UnplayedDecisions none() {
    return new UnplayedDecisions(Set.of());
  }

  /**
   * Adds each decision since the {@code first} of a failed switch, up to the {@code count} held.
   */
  UnplayedDecisions withThoseSince(int first, int count) {
    if (first < 0 || first > count) {
      throw new IllegalArgumentException("The first unplayed decision must be within those held");
    }

    var since = IntStream.range(first, count).boxed();
    return new UnplayedDecisions(
        Stream.concat(positions.stream(), since).collect(toUnmodifiableSet()));
  }

  boolean contains(int position) {
    return positions.contains(position);
  }
}
