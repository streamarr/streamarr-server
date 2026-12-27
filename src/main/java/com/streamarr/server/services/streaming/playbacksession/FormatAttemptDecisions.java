package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The decision of each format attempt that started. {@code started} numbers them. It counts a track
 * switch's format attempt (ADR 0043) and a software continuation (ADR 0044), which the
 * format-failure history does not count against the budget.
 */
record FormatAttemptDecisions(
    int started,
    @NonNull List<PlaybackDecision> inOrder,
    // One of them played PQ or HLG. A switch that failed as it started takes back what it added.
    boolean hdrPlayed) {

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
  }

  static FormatAttemptDecisions ofTheFirstFormatAttempt() {
    return new FormatAttemptDecisions(1, List.of(), false);
  }

  FormatAttemptDecisions startingAnother() {
    return new FormatAttemptDecisions(started + 1, inOrder, hdrPlayed);
  }

  /** The last format attempt never started, so the next one takes its number. */
  FormatAttemptDecisions givingOneBack() {
    return new FormatAttemptDecisions(started - 1, inOrder, hdrPlayed);
  }

  FormatAttemptDecisions adding(
      @NonNull StreamSessionFacts session, @NonNull Optional<DecisionReason> cause) {
    var decision = PlaybackDecision.of(started, session, cause);
    return new FormatAttemptDecisions(
        started,
        Stream.concat(inOrder.stream(), Stream.of(decision)).toList(),
        hdrPlayed || decision.video().output().videoRange() != VideoRange.SDR);
  }

  Optional<PlaybackDecision> of(@NonNull UUID streamSessionId) {
    return inOrder.stream()
        .filter(decision -> decision.streamSessionId().equals(streamSessionId))
        .findFirst();
  }

  /** Puts {@code changed} in place of the decision of the same stream session. */
  FormatAttemptDecisions replacing(@NonNull PlaybackDecision changed) {
    return new FormatAttemptDecisions(
        started,
        inOrder.stream()
            .map(decision ->
                decision.streamSessionId().equals(changed.streamSessionId()) ? changed : decision)
            .toList(),
        hdrPlayed);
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

  /**
   * A switch that opened on {@code earlier} failed as it started. What its stream sessions decided
   * stays in order, but never played (ADR 0106).
   */
  FormatAttemptDecisions restoringHdrPlayedFrom(@NonNull FormatAttemptDecisions earlier) {
    return new FormatAttemptDecisions(started, inOrder, earlier.hdrPlayed);
  }

  /** The last one, which the playback session just adopted, plays PQ or HLG. */
  boolean playsHdr() {
    return inOrder.getLast().video().output().videoRange() != VideoRange.SDR;
  }

  /**
   * The last one plays SDR of a source whose base is PQ, HLG or none, although {@code
   * viewerChoseHdr}, an earlier format attempt played PQ or HLG, or only the upload budget kept an
   * HDR copy from playing (ADR 0106).
   */
  boolean playsSdrWhereHdrWasKept(boolean viewerChoseHdr) {
    if (inOrder.isEmpty()) {
      return false;
    }

    var last = inOrder.getLast();
    var video = last.video();
    if (video.output().videoRange() != VideoRange.SDR
        || video.source().videoRange() == VideoRange.SDR) {
      return false;
    }

    return viewerChoseHdr
        || hdrPlayed
        || last.reasons().contains(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
  }
}
