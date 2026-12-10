package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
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
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final ChosenTrack A_SUBTITLE_TRACK =
      new ChosenTrack.Subtitle(new SubtitleTrackChoice.AtPosition(0), VIEWER_POSITION);
  private static final ChosenTrack AN_AUDIO_TRACK = new ChosenTrack.Audio(1, VIEWER_POSITION);
  private static final EncodeFormat SDR = EncodeFormat.SDR_8_BIT;
  private static final EncodeFormat PQ = EncodeFormat.hdr(VideoRange.PQ);
  private static final Duration CHOSEN_END = Duration.ofMinutes(42);
  private static final Duration FOUND_END = Duration.ofMinutes(41);
  private static final StartPlaybackSessionCommand START_COMMAND =
      StartPlaybackSessionCommand.builder()
          .mediaFileId(UUID.randomUUID())
          .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
          .capabilityDeclaration(defaultDeclarationBuilder().build())
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(8).build())
          .build();

  private final UUID streamSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should allow direct play, play Auto when it encodes and spend a format attempt when"
          + " playback starts on Original")
  void shouldAllowDirectPlayAndPlayAutoWhenItEncodesWhenPlaybackStartsOnOriginal() {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(streamSessionId, VideoQuality.ORIGINAL);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.empty())
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .spendsAFormatAttempt(true)
                .build());
  }

  @Test
  @DisplayName("Should play the requested quality tier when the first format attempt encodes")
  void shouldPlayTheRequestedQualityTierWhenTheFirstFormatAttemptEncodes() {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(streamSessionId, VideoQuality.HIGH_720P);

    assertThat(planned.playsWhenEncoding())
        .isEqualTo(PlayingChoice.requested(VideoQuality.HIGH_720P));
  }

  @Test
  @DisplayName(
      "Should allow direct play on the viewer's tracks, start position and chosen end when the"
          + " first format attempt starts")
  void shouldAllowDirectPlayOnTheViewersChoicesWhenTheFirstFormatAttemptStarts() {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(streamSessionId, VideoQuality.ORIGINAL);

    var command = FormatAttemptPlanner.commandFor(planned, stateBuilder().build());

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.empty())
                .build());
  }

  @Test
  @DisplayName(
      "Should encode the failed family in software on the playing choice and the format-failure"
          + " history when a software continuation starts")
  void shouldEncodeTheFailedFamilyInSoftwareOnTheHistoryWhenASoftwareContinuationStarts() {
    var history = new FormatFailureHistory();
    history.addFailedFormatAttempt(failed(new FailedFormatAttempt.Encode("h264", SDR)), ORIGINAL);
    history.addFailedFormatAttempt(failed(new FailedFormatAttempt.Encode("hevc", PQ)), ORIGINAL);
    history.addStreamsEndingEarly(Set.of(2));
    var state =
        stateBuilder()
            .playing(PlayingChoice.requested(VideoQuality.HIGH_720P))
            .formatFailureHistory(history)
            .build();
    var planned =
        FormatAttemptPlanner.planASoftwareContinuation(
            streamSessionId, state, new FailedFormatAttempt.Encode("av1", SDR));

    var command = FormatAttemptPlanner.commandFor(planned, state);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .options(
                    START_COMMAND.options().toBuilder().quality(VideoQuality.HIGH_720P).build())
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareEncodeCodecFamily(Optional.of("av1"))
                .excludedEncodeCodecFamilies(Set.of("h264"))
                .excludedEncodeFormats(Set.of(PQ))
                .streamsEndingEarly(Set.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should start on the new audio track at the viewer's position, ended only where every source"
          + " stream ended, when an audio switch starts beside the current stream session")
  void shouldStartOnTheNewAudioTrackWhenAnAudioSwitchStartsBesideTheCurrentStreamSession() {
    var state = stateBuilder().build();
    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(streamSessionId, state, AN_AUDIO_TRACK);

    var command = FormatAttemptPlanner.commandForATrackSwitchBeside(planned, state, AN_AUDIO_TRACK);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.empty())
                .audioTrackPosition(OptionalInt.of(1))
                .startPosition(Optional.of(VIEWER_POSITION))
                .fixedMediaEnd(Optional.of(FOUND_END))
                .build());
  }

  @Test
  @DisplayName(
      "Should start on the new subtitle choice at the viewer's position and keep the chosen end"
          + " when a subtitle switch starts beside the current stream session")
  void shouldStartOnTheNewSubtitleChoiceWhenASubtitleSwitchStartsBesideTheCurrentStreamSession() {
    var state =
        stateBuilder()
            .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
            .softwareEncodeCodecFamily(Optional.of("h264"))
            .build();
    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(streamSessionId, state, A_SUBTITLE_TRACK);

    var command =
        FormatAttemptPlanner.commandForATrackSwitchBeside(planned, state, A_SUBTITLE_TRACK);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.of("h264"))
                .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(0))
                .startPosition(Optional.of(VIEWER_POSITION))
                .build());
  }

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
    var failed = new FailedFormatAttempt.Encode("hevc", SDR);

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

  @Test
  @DisplayName(
      "Should keep what the encode may do and plays, and spend no format attempt, when a track"
          + " switch ends the encode first")
  void shouldKeepWhatTheEncodeMayDoAndPlaysWhenATrackSwitchEndsTheEncodeFirst() {
    var state = encodingStateBuilder().build();

    var planned =
        FormatAttemptPlanner.planATrackSwitchAfterTheEncode(streamSessionId, state, AN_AUDIO_TRACK);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareEncodeCodecFamily(Optional.of("h264"))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .spendsAFormatAttempt(false)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep what the failed stream session may do and plays, and spend no format attempt,"
          + " when playback returns to the earlier track")
  void shouldKeepWhatTheFailedStreamSessionMayDoAndPlaysWhenPlaybackReturnsToTheEarlierTrack() {
    var state = encodingStateBuilder().build();

    var planned =
        FormatAttemptPlanner.planTheReturnToTheEarlierTrack(
            streamSessionId, state, A_SUBTITLE_TRACK);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareEncodeCodecFamily(Optional.of("h264"))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .spendsAFormatAttempt(false)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep Original when it copies and play Auto named after the switched track when it"
          + " encodes, when playback returns to the earlier track from an Original copy")
  void shouldPlayAutoNamedAfterTheSwitchedTrackWhenTheReturnFromAnOriginalCopyEncodes() {
    var planned =
        FormatAttemptPlanner.planTheReturnToTheEarlierTrack(
            streamSessionId, stateBuilder().build(), A_SUBTITLE_TRACK);

    assertThat(planned.playsWhenCopying()).isEqualTo(ORIGINAL);
    assertThat(planned.playsWhenEncoding())
        .isEqualTo(
            new PlayingChoice(
                VideoQuality.AUTO, Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED)));
  }

  @Test
  @DisplayName(
      "Should drop direct play, keep the software-only codec family and spend no format attempt"
          + " when a track switch starts beside the current stream session")
  void shouldDropDirectPlayAndSpendNoFormatAttemptWhenATrackSwitchStartsBeside() {
    var state =
        stateBuilder()
            .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
            .softwareEncodeCodecFamily(Optional.of("h264"))
            .build();

    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(streamSessionId, state, A_SUBTITLE_TRACK);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .streamSessionId(streamSessionId)
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareEncodeCodecFamily(Optional.of("h264"))
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(
                    new PlayingChoice(
                        VideoQuality.AUTO,
                        Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED)))
                .spendsAFormatAttempt(false)
                .build());
  }

  @Test
  @DisplayName(
      "Should play Auto and name the audio track switch when an audio switch beside Original"
          + " encodes")
  void shouldPlayAutoAndNameTheAudioTrackSwitchWhenAnAudioSwitchBesideOriginalEncodes() {
    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(
            streamSessionId, stateBuilder().build(), AN_AUDIO_TRACK);

    assertThat(planned.playsWhenEncoding())
        .isEqualTo(
            new PlayingChoice(
                VideoQuality.AUTO, Optional.of(PlaybackFormatChange.AUDIO_TRACK_SWITCHED)));
  }

  @Test
  @DisplayName("Should keep a fixed quality when a track switch beside it encodes")
  void shouldKeepAFixedQualityWhenATrackSwitchBesideItEncodes() {
    var fixed = PlayingChoice.requested(VideoQuality.HIGH_720P);
    var state = stateBuilder().playing(fixed).encodeChoice(fixed).build();

    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(streamSessionId, state, AN_AUDIO_TRACK);

    assertThat(planned.playsWhenCopying()).isEqualTo(fixed);
    assertThat(planned.playsWhenEncoding()).isEqualTo(fixed);
  }

  private static PlaybackSessionState.PlaybackSessionStateBuilder encodingStateBuilder() {
    return stateBuilder()
        .playing(AUTO_STARTED_WITH_ENCODE)
        .encodeChoice(AUTO_STARTED_WITH_ENCODE)
        .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareEncodeCodecFamily(Optional.of("h264"));
  }

  private static PlaybackSessionState.PlaybackSessionStateBuilder stateBuilder() {
    return PlaybackSessionState.builder()
        .command(START_COMMAND)
        .playing(ORIGINAL)
        .encodeChoice(AUTO_STARTED_WITH_ENCODE)
        .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareEncodeCodecFamily(Optional.empty())
        .viewerChoices(
            new ViewerChoices(
                OptionalInt.of(3), new SubtitleTrackChoice.Off(), Optional.of(Duration.ZERO)))
        .knownMediaEnds(new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.of(FOUND_END)))
        .formatFailureHistory(new FormatFailureHistory());
  }

  // A command on what stateBuilder() holds. Each test names the constraint and the codec family.
  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder commandBuilder() {
    return CreateStreamSessionCommand.builder()
        .streamSessionId(streamSessionId)
        .mediaFileId(START_COMMAND.mediaFileId())
        .identity(START_COMMAND.identity())
        .options(START_COMMAND.options())
        .capabilityDeclaration(START_COMMAND.capabilityDeclaration())
        .audioTrackPosition(OptionalInt.of(3))
        .subtitleTrackChoice(new SubtitleTrackChoice.Off())
        .startPosition(Optional.of(Duration.ZERO))
        .fixedMediaEnd(Optional.of(CHOSEN_END));
  }

  private static FailedFormatAttempt failed(FailedFormatAttempt.Encode encode) {
    return new FailedFormatAttempt(new PlaybackSessionFailure.StartupFailed(), encode);
  }
}
