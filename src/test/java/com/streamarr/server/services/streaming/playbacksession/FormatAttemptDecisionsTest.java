package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Format Attempt Decisions Tests")
class FormatAttemptDecisionsTest {
  private static final Optional<DecisionReason> NO_CAUSE = Optional.empty();

  private final FormatAttemptDecisions first = FormatAttemptDecisions.ofTheFirstFormatAttempt();

  @Test
  @DisplayName("Should number each decision with its format attempt when format attempts start")
  void shouldNumberEachDecisionWithItsFormatAttemptWhenFormatAttemptsStart() {
    var decisions =
        first
            .adding(encodeOf(VideoRange.SDR), NO_CAUSE)
            .startingAnother()
            .startingAnother()
            .adding(encodeOf(VideoRange.SDR), Optional.of(DecisionReason.ENCODE_FAILED));

    assertThat(decisions.inOrder())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 3);
    assertThat(decisions.inOrder().getLast().reasons()).contains(DecisionReason.ENCODE_FAILED);
  }

  @Test
  @DisplayName(
      "Should give the next format attempt the same number when the last one never started")
  void shouldGiveTheNextFormatAttemptTheSameNumberWhenTheLastOneNeverStarted() {
    var decisions =
        first
            .startingAnother()
            .givingOneBack()
            .startingAnother()
            .adding(encodeOf(VideoRange.SDR), NO_CAUSE);

    assertThat(decisions.inOrder()).extracting(PlaybackDecision::formatAttempt).containsExactly(2);
  }

  @Test
  @DisplayName("Should find SDR in place of HDR when an earlier format attempt played HDR")
  void shouldFindSdrInPlaceOfHdrWhenAnEarlierFormatAttemptPlayedHdr() {
    var hdr = first.adding(encodeOf(VideoRange.PQ), NO_CAUSE);
    var thenSdr = hdr.startingAnother().adding(encodeOf(VideoRange.SDR), NO_CAUSE);

    assertThat(hdr.playsSdrWhereHdrWasKept(false)).isFalse();
    assertThat(thenSdr.playsSdrWhereHdrWasKept(false)).isTrue();
  }

  @Test
  @DisplayName("Should not count the HDR of a failed switch when its decision never played")
  void shouldNotCountTheHdrOfAFailedSwitchWhenItsDecisionNeverPlayed() {
    var decisions =
        first
            .adding(encodeOf(VideoRange.SDR), NO_CAUSE)
            .startingAnother()
            .adding(encodeOf(VideoRange.PQ), NO_CAUSE)
            .unplayedSince(1)
            .startingAnother()
            .adding(encodeOf(VideoRange.SDR), NO_CAUSE);

    assertThat(decisions.playsSdrWhereHdrWasKept(false)).isFalse();
  }

  @Test
  @DisplayName("Should find no SDR in place of HDR when no format attempt has a decision")
  void shouldFindNoSdrInPlaceOfHdrWhenNoFormatAttemptHasADecision() {
    assertThat(first.playsSdrWhereHdrWasKept(true)).isFalse();
  }

  @Test
  @DisplayName("Should refuse a decision when its format attempt has not started")
  void shouldRefuseADecisionWhenItsFormatAttemptHasNotStarted() {
    var second = first.startingAnother().adding(encodeOf(VideoRange.SDR), NO_CAUSE).inOrder();
    var unplayed = UnplayedDecisions.none();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new FormatAttemptDecisions(1, second, unplayed));
  }

  @Test
  @DisplayName("Should refuse an unplayed position when no decision is held there")
  void shouldRefuseAnUnplayedPositionWhenNoDecisionIsHeldThere() {
    var decisions = List.<PlaybackDecision>of();
    var unplayed = new UnplayedDecisions(Set.of(0));

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new FormatAttemptDecisions(1, decisions, unplayed));
  }

  @Test
  @DisplayName("Should refuse a second decision when only one format attempt started")
  void shouldRefuseASecondDecisionWhenOnlyOneFormatAttemptStarted() {
    var decided = first.adding(encodeOf(VideoRange.SDR), NO_CAUSE);
    var another = encodeOf(VideoRange.SDR);

    assertThatIllegalArgumentException().isThrownBy(() -> decided.adding(another, NO_CAUSE));
  }

  @Test
  @DisplayName("Should refuse a second decision when an earlier format attempt never decided")
  void shouldRefuseASecondDecisionWhenAnEarlierFormatAttemptNeverDecided() {
    var decided = first.startingAnother().adding(encodeOf(VideoRange.SDR), NO_CAUSE);
    var another = encodeOf(VideoRange.SDR);

    assertThatIllegalArgumentException().isThrownBy(() -> decided.adding(another, NO_CAUSE));
  }

  @Test
  @DisplayName(
      "Should refuse a decision whose format attempt never started when another one follows it")
  void shouldRefuseADecisionWhoseFormatAttemptNeverStartedWhenAnotherOneFollowsIt() {
    var decisions = List.of(theDecisionOf(3), theDecisionOf(1));
    var unplayed = UnplayedDecisions.none();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new FormatAttemptDecisions(2, decisions, unplayed));
  }

  @Test
  @DisplayName("Should refuse decisions when a later format attempt comes first")
  void shouldRefuseDecisionsWhenALaterFormatAttemptComesFirst() {
    var decisions = List.of(theDecisionOf(2), theDecisionOf(1));
    var unplayed = UnplayedDecisions.none();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new FormatAttemptDecisions(2, decisions, unplayed));
  }

  @Test
  @DisplayName("Should refuse to give a start back when none is left")
  void shouldRefuseToGiveAStartBackWhenNoneIsLeft() {
    var noneStarted = first.givingOneBack();

    assertThatIllegalArgumentException().isThrownBy(noneStarted::givingOneBack);
  }

  private static PlaybackDecision theDecisionOf(int formatAttempt) {
    return PlaybackDecision.of(formatAttempt, encodeOf(VideoRange.SDR), NO_CAUSE);
  }

  // It encodes an HDR source, so SDR can only follow from the server's decision.
  private static StreamSessionFacts encodeOf(VideoRange range) {
    var format = range == VideoRange.SDR ? EncodeFormat.SDR_8_BIT : EncodeFormat.hdr(range);
    var pq = VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.PQ);
    var source = VideoPlaybackFactsFixture.sdrH264FactsBuilder().dynamicRange(pq).build();
    return defaultSessionBuilder()
        .mediaProbe(defaultProbeBuilder().videoPlaybackFacts(Optional.of(source)).build())
        .transcodeDecision(fullTranscodeDecisionBuilder("hevc").videoEncodeFormat(format).build())
        .build()
        .facts();
  }
}
