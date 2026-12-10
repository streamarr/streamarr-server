package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Format Attempt Planner Tests")
class FormatAttemptPlannerTest {
  private static final PlayingChoice ORIGINAL = PlayingChoice.requested(VideoQuality.ORIGINAL);
  private static final PlayingChoice AUTO_AFTER_A_FAILED_COPY =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  private static final PlayingChoice AUTO_STARTED_WITH_ENCODE =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.STARTED_WITH_ENCODE));
  private static final PlayingChoice ORIGINAL_WITHOUT_DOLBY_VISION =
      new PlayingChoice(
          VideoQuality.ORIGINAL, Optional.of(PlaybackFormatChange.DOLBY_VISION_STRIPPED));

  private final UUID streamSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should encode only, keep no codec family on software and spend a format attempt when the"
          + " policy answers an encode")
  void shouldEncodeOnlyAndSpendAFormatAttemptWhenThePolicyAnswersAnEncode() {
    var planned =
        FormatAttemptPlanner.planAnEncodeAfterAFailure(
            streamSessionId, new NextFormatAttempt.Encode(AUTO_AFTER_A_FAILED_COPY));

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareEncodeCodecFamily(Optional.empty())
                .playsWhenCopying(AUTO_AFTER_A_FAILED_COPY)
                .playsWhenEncoding(AUTO_AFTER_A_FAILED_COPY)
                .spendsAFormatAttempt(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should copy or encode with the policy's two choices and spend a format attempt when the"
          + " policy answers a copy or an encode")
  void shouldCopyOrEncodeWithThePolicysTwoChoicesWhenThePolicyAnswersACopyOrAnEncode() {
    var autoAfterADirectPlay =
        new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.DIRECT_PLAY_FAILED));

    var planned =
        FormatAttemptPlanner.planACopyOrEncodeAfterAFailure(
            streamSessionId, new NextFormatAttempt.CopyOrEncode(ORIGINAL, autoAfterADirectPlay));

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.empty())
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(autoAfterADirectPlay)
                .spendsAFormatAttempt(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should copy with Dolby Vision stripped or encode and spend a format attempt when the policy"
          + " answers the stripped copy")
  void shouldCopyWithDolbyVisionStrippedOrEncodeWhenThePolicyAnswersTheStrippedCopy() {
    var planned =
        FormatAttemptPlanner.planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
            streamSessionId,
            new NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode(
                ORIGINAL_WITHOUT_DOLBY_VISION, AUTO_AFTER_A_FAILED_COPY));

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(
                    VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.empty())
                .playsWhenCopying(ORIGINAL_WITHOUT_DOLBY_VISION)
                .playsWhenEncoding(AUTO_AFTER_A_FAILED_COPY)
                .spendsAFormatAttempt(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep what the current format attempt may do and plays, without direct play, when its"
          + " copied streams have no samples")
  void shouldKeepWhatTheCurrentFormatAttemptMayDoAndPlaysWhenItsCopiedStreamsHaveNoSamples() {
    var state =
        stateBuilder()
            .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
            .softwareEncodeCodecFamily(Optional.of("h264"))
            .build();

    var planned = FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(streamSessionId, state);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.of("h264"))
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .spendsAFormatAttempt(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep an encode-only constraint when the copied streams of an encode have no samples")
  void shouldKeepAnEncodeOnlyConstraintWhenTheCopiedStreamsOfAnEncodeHaveNoSamples() {
    var state = stateBuilder().videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY).build();

    var planned = FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(streamSessionId, state);

    assertThat(planned.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @Test
  @DisplayName(
      "Should encode the failed codec family in software and spend no format attempt when a"
          + " hardware encoder fails")
  void shouldEncodeTheFailedCodecFamilyInSoftwareWhenAHardwareEncoderFails() {
    var state = stateBuilder().playing(AUTO_STARTED_WITH_ENCODE).build();
    var failed = new FailedFormatAttempt.Encode("hevc", EncodeFormat.SDR_8_BIT);

    var planned = FormatAttemptPlanner.planASoftwareContinuation(streamSessionId, state, failed);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareEncodeCodecFamily(Optional.of("hevc"))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .spendsAFormatAttempt(false)
                .build());
  }

  private static PlaybackSessionState.PlaybackSessionStateBuilder stateBuilder() {
    return PlaybackSessionState.builder()
        .playing(ORIGINAL)
        .encodeChoice(AUTO_STARTED_WITH_ENCODE)
        .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareEncodeCodecFamily(Optional.empty());
  }
}
