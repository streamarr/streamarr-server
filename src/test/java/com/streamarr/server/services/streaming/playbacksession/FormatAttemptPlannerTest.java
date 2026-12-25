package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Format Attempt Planner Tests")
class FormatAttemptPlannerTest {
  private static final PlayingChoice ORIGINAL = PlayingChoice.requested(VideoQuality.ORIGINAL);
  private static final PlayingChoice HIGH_720P = PlayingChoice.requested(VideoQuality.HIGH_720P);
  private static final PlayingChoice AUTO_AFTER_A_FAILED_COPY =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  private static final PlayingChoice AUTO_STARTED_WITH_ENCODE =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.STARTED_WITH_ENCODE));
  private static final PlayingChoice ORIGINAL_WITHOUT_DOLBY_VISION =
      new PlayingChoice(
          VideoQuality.ORIGINAL, Optional.of(PlaybackFormatChange.DOLBY_VISION_STRIPPED));
  private static final FailedFormatAttempt.Output A_DIRECT_PLAY =
      new FailedFormatAttempt.DirectPlay();
  private static final FailedFormatAttempt.Output A_COPY = new FailedFormatAttempt.Copy();
  private static final FailedFormatAttempt.Output A_DOLBY_VISION_COPY =
      new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final ChosenTrack A_SUBTITLE_TRACK =
      new ChosenTrack.Subtitle(new SubtitleTrackChoice.AtPosition(0), VIEWER_POSITION);
  private static final ChosenTrack AN_AUDIO_TRACK = new ChosenTrack.Audio(1, VIEWER_POSITION);
  private static final EncodeFormat SDR = EncodeFormat.SDR_8_BIT;
  private static final EncodeFormat PQ = EncodeFormat.hdr(VideoRange.PQ);
  private static final LowerVariantEncode A_LOWER_VARIANT =
      new LowerVariantEncode(EncodeCodecProfile.H264_HIGH, SDR);
  private static final Duration CHOSEN_END = Duration.ofMinutes(42);
  private static final Duration FOUND_END = Duration.ofMinutes(41);
  private static final StartPlaybackSessionCommand START_COMMAND =
      StartPlaybackSessionCommand.builder()
          .networkRoute(NetworkRoute.INTERNET)
          .playbackSessionId(UUID.randomUUID())
          .mediaFileId(UUID.randomUUID())
          .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
          .capabilityDeclaration(defaultDeclarationBuilder().build())
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(8).build())
          .build();

  private static final VideoFormatConstraint FROM_THE_HISTORY =
      VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE;

  private final StreamSessionRegistration registration =
      StreamSessionRegistration.forNewStreamSession();

  @Test
  @DisplayName(
      "Should allow direct play, play Auto when it encodes and spend a format attempt when"
          + " playback starts on Original")
  void shouldAllowDirectPlayAndPlayAutoWhenItEncodesWhenPlaybackStartsOnOriginal() {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(registration, VideoQuality.ORIGINAL);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName("Should play the requested quality tier when the first format attempt encodes")
  void shouldPlayTheRequestedQualityTierWhenTheFirstFormatAttemptEncodes() {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(registration, VideoQuality.HIGH_720P);

    assertThat(planned.playsWhenEncoding()).isEqualTo(HIGH_720P);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("entryPointsInPlaceOfTheCurrentStreamSession")
  @DisplayName(
      "Should start on the planned constraint and codec family, the playing choice, the viewer's"
          + " choices, the chosen end and the format-failure history when a format attempt starts")
  void shouldStartOnThePlanAndWhatThePlaybackSessionHoldsWhenAFormatAttemptStarts(
      EntryPoint entryPoint) {
    var history = FormatFailureHistory.none();
    history =
        history.withFailedFormatAttempt(
            failed(new FailedFormatAttempt.Encode("h264", SDR, Optional.empty())), HIGH_720P);
    history =
        history.withFailedFormatAttempt(
            failed(new FailedFormatAttempt.Encode("hevc", PQ, Optional.empty())), HIGH_720P);
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(
                new PlaybackSessionFailure.DolbyVisionConversionFailed(), A_DOLBY_VISION_COPY),
            HIGH_720P);
    history = history.withStreamsEndingEarly(Set.of(2));
    history = history.withFailedHardwareEncoder("av1");
    var basis =
        basisBuilder()
            .playing(HIGH_720P)
            .encodeChoice(HIGH_720P)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .formatFailureHistory(history)
            .build();
    var planned = entryPoint.plan().apply(registration, basis);

    var command = FormatAttemptPlanner.commandFor(planned, basis);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .options(
                    START_COMMAND.options().toBuilder().quality(VideoQuality.HIGH_720P).build())
                .videoFormatConstraint(entryPoint.constraint())
                .softwareContinuation(entryPoint.softwareContinuation())
                .failedLowerVariant(entryPoint.failedLowerVariant())
                .excludedEncodeCodecFamilies(Set.of("h264"))
                .excludedEncodeFormats(Set.of(PQ))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .streamsEndingEarly(Set.of(2))
                .build());
  }

  // Each entry point that plans a stream session in place of the current one, and what its
  // command may do from a history that rules out the Dolby Vision copy, with h264 on software.
  private static Stream<EntryPoint> entryPointsInPlaceOfTheCurrentStreamSession() {
    return Stream.of(
        EntryPoint.builder()
            .name("the first format attempt")
            .plan((registration, _) ->
                FormatAttemptPlanner.planTheFirstFormatAttempt(
                    registration, VideoQuality.HIGH_720P))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.empty())
            .build(),
        EntryPoint.builder()
            .name("an encode after a failure")
            .plan((registration, _) ->
                FormatAttemptPlanner.planAfterAFailure(
                    registration, NextFormatAttempt.Another.encoding(HIGH_720P)))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.empty())
            .build(),
        EntryPoint.builder()
            .name("a copy or an encode after a failure")
            .plan((registration, _) ->
                FormatAttemptPlanner.planAfterAFailure(
                    registration,
                    new NextFormatAttempt.Another(
                        VideoFormatConstraint.COPY_OR_ENCODE, HIGH_720P, HIGH_720P)))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.empty())
            .build(),
        EntryPoint.builder()
            .name("a copy without Dolby Vision or an encode after a failure")
            .plan((registration, _) ->
                FormatAttemptPlanner.planAfterAFailure(
                    registration,
                    new NextFormatAttempt.Another(
                        VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE,
                        HIGH_720P,
                        HIGH_720P)))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.empty())
            .build(),
        EntryPoint.builder()
            .name("the recovery from copied streams without samples")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(
                    registration, currentOn(basis)))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build(),
        EntryPoint.builder()
            .name("the recovery from a copy's copied streams without samples")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(
                    registration, currentOn(basis)))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build(),
        EntryPoint.builder()
            .name("a software continuation")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planASoftwareContinuation(
                    registration,
                    currentOn(basis),
                    new FailedFormatAttempt.Encode("av1", SDR, Optional.empty())))
            .constraint(VideoFormatConstraint.ENCODE_ONLY)
            .softwareContinuation(Optional.of(new SoftwareContinuation("av1", SDR)))
            .build(),
        EntryPoint.builder()
            .name("the copy alone after a lower variant failed")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planTheCopyAlone(
                    registration, currentOn(basis), A_LOWER_VARIANT))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.empty())
            .failedLowerVariant(Optional.of(A_LOWER_VARIANT))
            .build(),
        EntryPoint.builder()
            .name("a track switch after the encode")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build(),
        EntryPoint.builder()
            .name("the return to the earlier track")
            .plan((registration, basis) ->
                FormatAttemptPlanner.planForATrackSwitch(registration, basis, A_SUBTITLE_TRACK))
            .constraint(FROM_THE_HISTORY)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build());
  }

  @Builder
  record EntryPoint(
      String name,
      BiFunction<StreamSessionRegistration, FormatAttemptBasis, PlannedStreamSession> plan,
      VideoFormatConstraint constraint,
      Optional<SoftwareContinuation> softwareContinuation,
      Optional<LowerVariantEncode> failedLowerVariant) {

    @SuppressWarnings({"java:S1068", "java:S9438"})
    static class EntryPointBuilder {
      private Optional<LowerVariantEncode> failedLowerVariant = Optional.empty();
    }

    @Override
    public String toString() {
      return name;
    }
  }

  // ADR 0100: no later format attempt of the playback session, a track switch's included, encodes
  // a codec family on a hardware encoder after that family's hardware encoder failed.
  @Test
  @DisplayName(
      "Should hold the codec family to software encoders when a track switch starts beside the"
          + " current stream session after the family's hardware encoder failed")
  void shouldHoldTheCodecFamilyToSoftwareEncodersWhenATrackSwitchStartsAfterAHardwareFailure() {
    var history = FormatFailureHistory.none();
    history = history.withFailedHardwareEncoder("hevc");
    var basis = basisBuilder().formatFailureHistory(history).build();
    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK);

    var command = FormatAttemptPlanner.commandForATrackSwitchBeside(planned, basis, AN_AUDIO_TRACK);

    assertThat(command.excludedHardwareEncodeCodecFamilies()).containsExactly("hevc");
  }

  @Test
  @DisplayName(
      "Should start on the new audio track at the viewer's position, bounded only where every"
          + " source stream ended, when an audio switch starts beside the current stream session")
  void shouldStartOnTheNewAudioTrackWhenAnAudioSwitchStartsBesideTheCurrentStreamSession() {
    var basis = basisBuilder().build();
    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK);

    var command = FormatAttemptPlanner.commandForATrackSwitchBeside(planned, basis, AN_AUDIO_TRACK);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .audioTrackPosition(OptionalInt.of(1))
                .startPosition(Optional.of(VIEWER_POSITION))
                .fixedMediaEnd(Optional.empty())
                .build());
  }

  @Test
  @DisplayName(
      "Should start on the new subtitle choice at the viewer's position and keep the chosen end"
          + " when a subtitle switch starts beside the current stream session")
  void shouldStartOnTheNewSubtitleChoiceWhenASubtitleSwitchStartsBesideTheCurrentStreamSession() {
    var basis =
        basisBuilder()
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build();
    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, A_SUBTITLE_TRACK);

    var command =
        FormatAttemptPlanner.commandForATrackSwitchBeside(planned, basis, A_SUBTITLE_TRACK);

    assertThat(command)
        .isEqualTo(
            commandBuilder()
                .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(0))
                .startPosition(Optional.of(VIEWER_POSITION))
                .build());
  }

  @Test
  @DisplayName(
      "Should encode only, keep no codec family on software and spend a format attempt when the"
          + " policy answers an encode")
  void shouldEncodeOnlyAndSpendAFormatAttemptWhenThePolicyAnswersAnEncode() {
    var basis = basisBuilder().formatFailureHistory(afterAFailed(A_COPY)).build();

    var planned =
        FormatAttemptPlanner.planAfterAFailure(
            registration, NextFormatAttempt.Another.encoding(AUTO_AFTER_A_FAILED_COPY));

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .playsWhenCopying(AUTO_AFTER_A_FAILED_COPY)
                .playsWhenEncoding(AUTO_AFTER_A_FAILED_COPY)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should copy or encode with the policy's two choices and spend a format attempt when the"
          + " policy answers a copy or an encode")
  void shouldCopyOrEncodeWithThePolicysTwoChoicesWhenThePolicyAnswersACopyOrAnEncode() {
    var autoAfterADirectPlay =
        new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.DIRECT_PLAY_FAILED));
    var basis = basisBuilder().formatFailureHistory(afterAFailed(A_DIRECT_PLAY)).build();

    var planned =
        FormatAttemptPlanner.planAfterAFailure(
            registration,
            new NextFormatAttempt.Another(
                VideoFormatConstraint.COPY_OR_ENCODE, ORIGINAL, autoAfterADirectPlay));

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(autoAfterADirectPlay)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should copy with Dolby Vision stripped or encode and spend a format attempt when the policy"
          + " answers the stripped copy")
  void shouldCopyWithDolbyVisionStrippedOrEncodeWhenThePolicyAnswersTheStrippedCopy() {
    var basis = basisBuilder().formatFailureHistory(afterAFailed(A_DOLBY_VISION_COPY)).build();

    var planned =
        FormatAttemptPlanner.planAfterAFailure(
            registration,
            new NextFormatAttempt.Another(
                VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE,
                ORIGINAL_WITHOUT_DOLBY_VISION,
                AUTO_AFTER_A_FAILED_COPY));

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .playsWhenCopying(ORIGINAL_WITHOUT_DOLBY_VISION)
                .playsWhenEncoding(AUTO_AFTER_A_FAILED_COPY)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should allow a copy or an encode and keep what the current format attempt plays when its"
          + " copied streams have no samples and nothing failed")
  void shouldAllowACopyOrAnEncodeWhenTheCopiedStreamsHaveNoSamplesAndNothingFailed() {
    var basis =
        basisBuilder()
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build();

    var planned =
        FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(registration, currentOn(basis));

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep what the copy may do and plays when it copies, without direct play, and play"
          + " Auto after a failed copy when it encodes, when Original's copied streams have no"
          + " samples")
  void shouldPlayAutoAfterAFailedCopyWhenOriginalsCopiedStreamsHaveNoSamples() {
    var basis =
        basisBuilder()
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build();

    var planned =
        FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(
            registration, currentOn(basis));

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(AUTO_AFTER_A_FAILED_COPY)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should play Auto after a failed copy when Original's copied streams have no samples after"
          + " a track switch")
  void shouldPlayAutoAfterAFailedCopyWhenOriginalsCopiedStreamsHaveNoSamplesAfterATrackSwitch() {
    var basis =
        basisBuilder()
            .encodeChoice(
                new PlayingChoice(
                    VideoQuality.AUTO, Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED)))
            .build();

    var planned =
        FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(
            registration, currentOn(basis));

    assertThat(planned.playsWhenEncoding()).isEqualTo(AUTO_AFTER_A_FAILED_COPY);
  }

  @Test
  @DisplayName(
      "Should keep the encode choice of a quality tier's copy without Dolby Vision when its copied"
          + " streams have no samples")
  void shouldKeepTheEncodeChoiceOfAQualityTiersCopyWithoutDolbyVisionWhenItsStreamsHaveNoSamples() {
    var stripped =
        new PlayingChoice(
            VideoQuality.HIGH_720P, Optional.of(PlaybackFormatChange.DOLBY_VISION_STRIPPED));
    var afterAFailedCopy =
        new PlayingChoice(VideoQuality.HIGH_720P, Optional.of(PlaybackFormatChange.COPY_FAILED));
    var basis = basisBuilder().playing(stripped).encodeChoice(afterAFailedCopy).build();

    var planned =
        FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(
            registration, currentOn(basis));

    assertThat(planned.playsWhenCopying()).isEqualTo(stripped);
    assertThat(planned.playsWhenEncoding()).isEqualTo(afterAFailedCopy);
  }

  @Test
  @DisplayName("Should encode only when the copied streams have no samples after a copy failed")
  void shouldEncodeOnlyWhenTheCopiedStreamsHaveNoSamplesAfterACopyFailed() {
    var basis = basisBuilder().formatFailureHistory(afterAFailed(A_COPY)).build();

    var planned =
        FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(registration, currentOn(basis));

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @Test
  @DisplayName(
      "Should encode the failed codec family in software and spend no format attempt when a"
          + " hardware encoder fails")
  void shouldEncodeTheFailedCodecFamilyInSoftwareWhenAHardwareEncoderFails() {
    var basis = basisBuilder().playing(AUTO_STARTED_WITH_ENCODE).build();
    var failed = new FailedFormatAttempt.Encode("hevc", SDR, Optional.empty());

    var planned =
        FormatAttemptPlanner.planASoftwareContinuation(registration, currentOn(basis), failed);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareContinuation(Optional.of(new SoftwareContinuation("hevc", SDR)))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep what the copy may do and plays, continue no encode and spend no format attempt"
          + " when a lower variant fails beside a copy that followed a software continuation")
  void shouldKeepWhatTheCopyMayDoAndPlaysAndContinueNoEncodeWhenALowerVariantFails() {
    var auto = PlayingChoice.requested(VideoQuality.AUTO);
    var basis =
        basisBuilder()
            .playing(auto)
            .encodeChoice(auto)
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build();

    var planned =
        FormatAttemptPlanner.planTheCopyAlone(registration, currentOn(basis), A_LOWER_VARIANT);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .failedLowerVariant(Optional.of(A_LOWER_VARIANT))
                .playsWhenCopying(auto)
                .playsWhenEncoding(auto)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep what the encode may do and plays, and spend no format attempt, when a track"
          + " switch ends the encode first")
  void shouldKeepWhatTheEncodeMayDoAndPlaysWhenATrackSwitchEndsTheEncodeFirst() {
    var basis = encodingBasisBuilder().build();

    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK);

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should allow a copy or an encode when a track switch ends an encode that no failure"
          + " preceded")
  void shouldAllowACopyOrAnEncodeWhenATrackSwitchEndsAnEncodeThatNoFailurePreceded() {
    var basis = encodingBasisBuilder().formatFailureHistory(FormatFailureHistory.none()).build();

    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK);

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
  }

  @Test
  @DisplayName(
      "Should keep what the failed stream session may do and plays, and spend no format attempt,"
          + " when playback returns to the earlier track")
  void shouldKeepWhatTheFailedStreamSessionMayDoAndPlaysWhenPlaybackReturnsToTheEarlierTrack() {
    var basis = encodingBasisBuilder().build();

    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, A_SUBTITLE_TRACK);

    assertThat(FormatAttemptPlanner.commandFor(planned, basis).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .playsWhenCopying(AUTO_STARTED_WITH_ENCODE)
                .playsWhenEncoding(AUTO_STARTED_WITH_ENCODE)
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should keep Original when it copies and play Auto named after the switched track when it"
          + " encodes, when playback returns to the earlier track from an Original copy")
  void shouldPlayAutoNamedAfterTheSwitchedTrackWhenTheReturnFromAnOriginalCopyEncodes() {
    var planned =
        FormatAttemptPlanner.planForATrackSwitch(
            registration, basisBuilder().build(), A_SUBTITLE_TRACK);

    assertThat(planned.playsWhenCopying()).isEqualTo(ORIGINAL);
    assertThat(planned.playsWhenEncoding())
        .isEqualTo(
            new PlayingChoice(
                VideoQuality.AUTO, Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED)));
  }

  @Test
  @DisplayName(
      "Should allow a copy or an encode, keep the software-only codec family and spend no format"
          + " attempt when a track switch starts beside the current stream session")
  void shouldAllowACopyOrAnEncodeAndSpendNoFormatAttemptWhenATrackSwitchStartsBeside() {
    var basis =
        basisBuilder()
            .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
            .build();

    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, A_SUBTITLE_TRACK);

    assertThat(planned)
        .isEqualTo(
            PlannedStreamSession.builder()
                .registration(registration)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
                .playsWhenCopying(ORIGINAL)
                .playsWhenEncoding(
                    new PlayingChoice(
                        VideoQuality.AUTO,
                        Optional.of(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED)))
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build());
  }

  @Test
  @DisplayName(
      "Should play Auto and name the audio track switch when an audio switch beside Original"
          + " encodes")
  void shouldPlayAutoAndNameTheAudioTrackSwitchWhenAnAudioSwitchBesideOriginalEncodes() {
    var planned =
        FormatAttemptPlanner.planForATrackSwitch(
            registration, basisBuilder().build(), AN_AUDIO_TRACK);

    assertThat(planned.playsWhenEncoding())
        .isEqualTo(
            new PlayingChoice(
                VideoQuality.AUTO, Optional.of(PlaybackFormatChange.AUDIO_TRACK_SWITCHED)));
  }

  @Test
  @DisplayName("Should keep a fixed quality when a track switch beside it encodes")
  void shouldKeepAFixedQualityWhenATrackSwitchBesideItEncodes() {
    var fixed = HIGH_720P;
    var basis = basisBuilder().playing(fixed).encodeChoice(fixed).build();

    var planned = FormatAttemptPlanner.planForATrackSwitch(registration, basis, AN_AUDIO_TRACK);

    assertThat(planned.playsWhenCopying()).isEqualTo(fixed);
    assertThat(planned.playsWhenEncoding()).isEqualTo(fixed);
  }

  private static FormatAttemptBasis.FormatAttemptBasisBuilder encodingBasisBuilder() {
    return basisBuilder()
        .playing(AUTO_STARTED_WITH_ENCODE)
        .encodeChoice(AUTO_STARTED_WITH_ENCODE)
        .softwareContinuation(Optional.of(new SoftwareContinuation("h264", SDR)))
        .formatFailureHistory(afterAFailed(A_COPY));
  }

  private static FormatAttemptBasis.FormatAttemptBasisBuilder basisBuilder() {
    return FormatAttemptBasis.builder()
        .command(START_COMMAND)
        .playing(ORIGINAL)
        .encodeChoice(AUTO_STARTED_WITH_ENCODE)
        .softwareContinuation(Optional.empty())
        .chosenMedia(
            new ChosenMedia(
                new ViewerChoices(
                    OptionalInt.of(3), new SubtitleTrackChoice.Off(), Optional.of(Duration.ZERO)),
                new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.of(FOUND_END))))
        .formatFailureHistory(FormatFailureHistory.none());
  }

  private static CurrentFormatAttempt currentOn(FormatAttemptBasis basis) {
    var planned =
        PlannedStreamSession.builder()
            .registration(StreamSessionRegistration.forNewStreamSession())
            .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
            .softwareContinuation(basis.softwareContinuation())
            .playsWhenCopying(basis.playing())
            .playsWhenEncoding(basis.encodeChoice())
            .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
            .build();
    return CurrentFormatAttempt.Pending.of(planned, Optional.empty());
  }

  // A command on what basisBuilder() holds. Each test names the constraint and the codec family.
  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder commandBuilder() {
    return CreateStreamSessionCommand.builder()
        .networkRoute(NetworkRoute.INTERNET)
        .playbackSessionId(START_COMMAND.playbackSessionId())
        .registration(registration)
        .mediaFileId(START_COMMAND.mediaFileId())
        .identity(START_COMMAND.identity())
        .options(START_COMMAND.options())
        .capabilityDeclaration(START_COMMAND.capabilityDeclaration())
        .audioTrackPosition(OptionalInt.of(3))
        .subtitleTrackChoice(new SubtitleTrackChoice.Off())
        .startPosition(Optional.of(Duration.ZERO))
        .fixedMediaEnd(Optional.of(CHOSEN_END))
        .foundMediaEnd(Optional.of(FOUND_END));
  }

  private static FormatFailureHistory afterAFailed(FailedFormatAttempt.Output output) {
    var history = FormatFailureHistory.none();
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(
                new PlaybackSessionFailure.FixedFormatFailed(PlaybackFormatFailure.DECODE_ERROR),
                output),
            ORIGINAL);
    return history;
  }

  private static FailedFormatAttempt failed(FailedFormatAttempt.Encode encode) {
    return new FailedFormatAttempt(new PlaybackSessionFailure.StartupFailed(), encode);
  }
}
