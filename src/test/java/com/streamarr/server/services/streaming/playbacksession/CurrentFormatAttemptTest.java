package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.playbacksession.CurrentFormatAttempt.Pending;
import com.streamarr.server.services.streaming.playbacksession.CurrentFormatAttempt.Ready;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Current Format Attempt Tests")
class CurrentFormatAttemptTest {
  private static final PlayingChoice ORIGINAL = PlayingChoice.requested(VideoQuality.ORIGINAL);
  private static final PlayingChoice AUTO_AFTER_A_FAILED_COPY =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  private static final PlayingChoice AUTO = PlayingChoice.requested(VideoQuality.AUTO);
  private static final PlayingChoice AUTO_WITHOUT_HDR =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.HDR_NOT_KEPT));

  @ParameterizedTest
  @MethodSource("streamSessionsThatKeepTheVideo")
  @DisplayName("Should play the choice for a copy when the stream session keeps the source video")
  void shouldPlayTheChoiceForACopyWhenTheStreamSessionKeepsTheSourceVideo(
      StreamSessionFacts session) {
    var ready = Ready.playing(session, planned(ORIGINAL, AUTO_AFTER_A_FAILED_COPY));

    assertThat(ready.choice()).isEqualTo(ORIGINAL);
    assertThat(ready.encodeChoice()).isEqualTo(AUTO_AFTER_A_FAILED_COPY);
  }

  static Stream<Named<StreamSessionFacts>> streamSessionsThatKeepTheVideo() {
    return Stream.of(
        Named.of("direct play", directPlaySessionBuilder().transcodeDecision(null).build().facts()),
        Named.of(
            "a copy",
            defaultSessionBuilder()
                .transcodeDecision(remuxDecisionBuilder().build())
                .build()
                .facts()));
  }

  @Test
  @DisplayName("Should play the choice for an encode when the stream session encodes the video")
  void shouldPlayTheChoiceForAnEncodeWhenTheStreamSessionEncodesTheVideo() {
    var ready = Ready.playing(encode(), planned(ORIGINAL, AUTO_AFTER_A_FAILED_COPY));

    assertThat(ready.choice()).isEqualTo(AUTO_AFTER_A_FAILED_COPY);
  }

  @Test
  @DisplayName("Should name HDR not kept for every later encode when it names no other change")
  void shouldNameHdrNotKeptForEveryLaterEncodeWhenItNamesNoOtherChange() {
    var ready = Ready.playing(encode(), planned(AUTO, AUTO)).namingHdrNotKept();

    assertThat(ready.choice()).isEqualTo(AUTO_WITHOUT_HDR);
    assertThat(ready.encodeChoice()).isEqualTo(AUTO_WITHOUT_HDR);
  }

  @Test
  @DisplayName("Should keep the earlier format change when HDR is not kept as well")
  void shouldKeepTheEarlierFormatChangeWhenHdrIsNotKeptAsWell() {
    var ready =
        Ready.playing(encode(), planned(ORIGINAL, AUTO_AFTER_A_FAILED_COPY)).namingHdrNotKept();

    assertThat(ready.choice()).isEqualTo(AUTO_AFTER_A_FAILED_COPY);
  }

  @Test
  @DisplayName("Should take back only HDR not kept when the SDR that named it never played")
  void shouldTakeBackOnlyHdrNotKeptWhenTheSdrThatNamedItNeverPlayed() {
    var named = Ready.playing(encode(), planned(AUTO, AUTO_WITHOUT_HDR));
    var failedCopy = Ready.playing(encode(), planned(ORIGINAL, AUTO_AFTER_A_FAILED_COPY));

    assertThat(named.withoutHdrNotKept().choice()).isEqualTo(AUTO);
    assertThat(named.withoutHdrNotKept().encodeChoice()).isEqualTo(AUTO);
    assertThat(failedCopy.withoutHdrNotKept()).isEqualTo(failedCopy);
  }

  // ADR 0100: a failed continuation fails the encode that it continued, and only the counted format
  // attempt after that failure can end playback with the continuation's failure.
  @ParameterizedTest(name = "{0}")
  @MethodSource("startsThatRecoverFromNoFailedEncode")
  @DisplayName(
      "Should refuse the failure of a software continuation when the start is no counted recovery"
          + " from a failed encode")
  void shouldRefuseAFailedContinuationWhenTheStartIsNoCountedRecoveryFromAFailedEncode(
      Pending start) {
    var afterAFailure =
        start.toBuilder()
            .failedContinuation(Optional.of(new PlaybackSessionFailure.StartupFailed()));

    assertThatIllegalArgumentException().isThrownBy(afterAFailure::build);
  }

  static Stream<Named<Pending>> startsThatRecoverFromNoFailedEncode() {
    return Stream.of(
        Named.of(
            "the first format attempt",
            Pending.of(
                plannedBuilder(BudgetUse.SPENDS_A_FORMAT_ATTEMPT).build(), Optional.empty())),
        Named.of(
            "the software continuation itself",
            Pending.of(
                plannedBuilder(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT).build(),
                Optional.of(DecisionReason.HARDWARE_ENCODER_FAILED))),
        Named.of(
            "a counted recovery from a failed copy",
            Pending.of(
                plannedBuilder(BudgetUse.SPENDS_A_FORMAT_ATTEMPT).build(),
                Optional.of(DecisionReason.COPY_FAILED))),
        Named.of(
            "a recovery from a failed encode that spends no format attempt",
            Pending.of(
                plannedBuilder(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT).build(),
                Optional.of(DecisionReason.ENCODE_FAILED))));
  }

  private static StreamSessionFacts encode() {
    return defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264")).build().facts();
  }

  private static PlannedStreamSession planned(
      PlayingChoice whenCopying, PlayingChoice whenEncoding) {
    return plannedBuilder(BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
        .playsWhenCopying(whenCopying)
        .playsWhenEncoding(whenEncoding)
        .build();
  }

  private static PlannedStreamSession.PlannedStreamSessionBuilder plannedBuilder(
      BudgetUse budgetUse) {
    return PlannedStreamSession.builder()
        .registration(StreamSessionRegistration.forNewStreamSession())
        .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(AUTO)
        .playsWhenEncoding(AUTO)
        .budgetUse(budgetUse);
  }
}
