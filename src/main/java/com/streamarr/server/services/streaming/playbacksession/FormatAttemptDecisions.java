package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The decision of each format attempt that started. {@code started} numbers them. It counts a track
 * switch's format attempt (ADR 0043) and a software continuation (ADR 0044), which the
 * format-failure history does not count against the budget.
 */
record FormatAttemptDecisions(
    int started, @NonNull List<PlaybackDecision> inOrder, @NonNull UnplayedDecisions unplayed) {

  FormatAttemptDecisions {
    inOrder = List.copyOf(inOrder);
    if (started < 0) {
      throw new IllegalArgumentException("Only a format attempt that started can be given back");
    }

    var earlier = 0;
    for (var decision : inOrder) {
      if (decision.formatAttempt() <= earlier || decision.formatAttempt() > started) {
        throw new IllegalArgumentException("Each decision belongs to a start of its own");
      }

      earlier = decision.formatAttempt();
    }

    var held = inOrder.size();
    if (unplayed.positions().stream().anyMatch(position -> position >= held)) {
      throw new IllegalArgumentException("Only a held decision can be unplayed");
    }
  }

  static FormatAttemptDecisions ofTheFirstFormatAttempt() {
    return new FormatAttemptDecisions(1, List.of(), UnplayedDecisions.none());
  }

  FormatAttemptDecisions startingAnother() {
    return new FormatAttemptDecisions(started + 1, inOrder, unplayed);
  }

  /** The last format attempt never started, so the next one takes its number. */
  FormatAttemptDecisions givingOneBack() {
    return new FormatAttemptDecisions(started - 1, inOrder, unplayed);
  }

  FormatAttemptDecisions adding(
      @NonNull StreamSessionFacts session, @NonNull Optional<DecisionReason> cause) {
    var decision = PlaybackDecision.of(started, session, cause);
    return holding(Stream.concat(inOrder.stream(), Stream.of(decision)).toList());
  }

  Optional<PlaybackDecision> of(@NonNull UUID streamSessionId) {
    return inOrder.stream()
        .filter(decision -> decision.streamSessionId().equals(streamSessionId))
        .findFirst();
  }

  /** Puts {@code changed} in place of the decision of the same stream session. */
  FormatAttemptDecisions replacing(@NonNull PlaybackDecision changed) {
    return holding(
        inOrder.stream()
            .map(decision ->
                decision.streamSessionId().equals(changed.streamSessionId()) ? changed : decision)
            .toList());
  }

  /**
   * The decision of {@code session} shows the fetched track from now on. Fetching the same track
   * twice changes nothing more.
   */
  FormatAttemptDecisions showingTheFetchedAudioTrack(
      @NonNull StreamSessionFacts session, int streamIndex) {
    return of(session.streamSessionId())
        .flatMap(shown -> shown.withFetchedAudioTrack(session, streamIndex))
        .map(this::replacing)
        .orElse(this);
  }

  /** The stream sessions that a failed switch started since {@code first} never played. */
  FormatAttemptDecisions unplayedSince(int first) {
    return new FormatAttemptDecisions(
        started, inOrder, unplayed.withThoseSince(first, inOrder.size()));
  }

  boolean anEarlierFormatAttemptPlayedHdr() {
    return IntStream.range(0, inOrder.size() - 1)
        .filter(position -> !unplayed.contains(position))
        .anyMatch(
            position -> inOrder.get(position).video().output().videoRange() != VideoRange.SDR);
  }

  /**
   * The last one plays SDR of a source whose base is PQ, HLG or none, although {@code
   * viewerChoseHdr} or an earlier format attempt played PQ or HLG (ADR 0106).
   */
  boolean playsSdrWhereHdrWasKept(boolean viewerChoseHdr) {
    if (inOrder.isEmpty()) {
      return false;
    }

    var video = inOrder.getLast().video();
    if (video.output().videoRange() != VideoRange.SDR
        || video.source().videoRange() == VideoRange.SDR) {
      return false;
    }

    return viewerChoseHdr || anEarlierFormatAttemptPlayedHdr();
  }

  private FormatAttemptDecisions holding(List<PlaybackDecision> held) {
    return new FormatAttemptDecisions(started, held, unplayed);
  }
}
