package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.PlaybackSessionProto;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.PgsDocument;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.VideoFormat;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Messages Tests")
class PlaybackSessionMessagesTest {

  @Test
  @DisplayName(
      "Should read back every value of a playback session when its change travels as a message")
  void shouldReadBackEveryValueOfAPlaybackSessionWhenItsChangeTravelsAsAMessage() {
    var details =
        playbackSession()
            .formatChange(Optional.of(PlaybackFormatChange.HDR_NOT_KEPT))
            .formatChangeCause(Optional.of(new UploadBudgetCause(40)))
            .offeredChoices(List.of(VideoQuality.values()))
            .imageSubtitleTracks(
                List.of(
                    ImageSubtitleTrack.builder()
                        .position(3)
                        .name("English SDH")
                        .format(ImageSubtitleFormat.VOBSUB)
                        .language(Optional.of("en"))
                        .forced(true)
                        .hearingImpaired(true)
                        .build()))
            .currentFormatAttempt(
                new PlaybackSessionDetails.FormatAttempt.Ready(
                    streamSession().delivery(hlsWithEveryValue()).build()))
            .decisions(List.of(decision(1), decision(2)))
            .trackSwitchFailure(Optional.of(SwitchedTrack.SUBTITLE))
            .build();
    var change =
        change(details)
            .replacementSubtitleTracks(List.of(replacementSubtitleTrack().build()))
            .build();

    assertThat(travelled(change)).isEqualTo(change);
  }

  static Stream<PlaybackSessionChange> changesWithoutOptionalValues() {
    var hls =
        StreamSessionDetails.Hls.builder()
            .transcodeMode(TranscodeMode.REMUX)
            .replacementAudioTracks(List.of())
            .normalEnd(Optional.empty())
            .startingSubtitleRendition(Optional.empty())
            .burnedInSubtitleTrackPosition(OptionalInt.empty())
            .build();
    var withoutParts =
        streamSession()
            .startPosition(Optional.empty())
            .subtitleTracks(List.of())
            .pgsDocuments(List.of())
            .fonts(List.of())
            .audioSelection(
                Optional.of(new StreamSessionDetails.AudioSelection(0, false, Optional.empty())))
            .delivery(hls)
            .build();
    var directPlay =
        StreamSessionDetails.DirectPlay.builder()
            .sourceContainer(SourceContainer.AVI)
            .audioTrackPosition(OptionalInt.empty())
            .audioTracks(List.of())
            .build();
    var partsWithoutOptionalValues =
        streamSession()
            .subtitleTracks(
                List.of(
                    subtitleTrack()
                        .language(Optional.empty())
                        .originalDocument(Optional.empty())
                        .build()))
            .audioSelection(Optional.empty())
            .delivery(directPlay)
            .build();
    var imageTrack =
        ImageSubtitleTrack.builder()
            .position(0)
            .name("Track 1")
            .format(ImageSubtitleFormat.PGS)
            .language(Optional.empty())
            .forced(false)
            .hearingImpaired(false)
            .build();
    var forcedReplacement =
        replacementSubtitleTrack().language(Optional.empty()).forced(true).preferred(false).build();
    return Stream.of(
        change(
                playbackSession()
                    .currentFormatAttempt(
                        new PlaybackSessionDetails.FormatAttempt.Ready(withoutParts))
                    .build())
            .build(),
        change(
                playbackSession()
                    .imageSubtitleTracks(List.of(imageTrack))
                    .currentFormatAttempt(
                        new PlaybackSessionDetails.FormatAttempt.Ready(partsWithoutOptionalValues))
                    .build())
            .replacementSubtitleTracks(List.of(forcedReplacement))
            .build());
  }

  @ParameterizedTest
  @MethodSource("changesWithoutOptionalValues")
  @DisplayName(
      "Should read back a playback session without optional values when its change travels as a"
          + " message")
  void shouldReadBackAPlaybackSessionWithoutOptionalValuesWhenItsChangeTravelsAsAMessage(
      PlaybackSessionChange change) {
    assertThat(travelled(change)).isEqualTo(change);
  }

  @Test
  @DisplayName("Should name the publishing server instance when it writes a change as a message")
  void shouldNameThePublishingServerInstanceWhenItWritesAChangeAsAMessage() {
    var serverInstanceId = UUID.randomUUID();

    var message =
        PlaybackSessionMessages.toMessage(
            serverInstanceId, change(playbackSession().build()).build());

    assertThat(message.getServerInstanceId()).isEqualTo(serverInstanceId.toString());
  }

  static Stream<PlaybackSessionDetails.FormatAttempt> formatAttempts() {
    var streamSessionId = UUID.randomUUID();
    var directPlay =
        StreamSessionDetails.DirectPlay.builder()
            .sourceContainer(SourceContainer.MATROSKA)
            .audioTrackPosition(OptionalInt.of(1))
            .audioTracks(
                List.of(
                    new StreamSessionDetails.AudioTrack(Optional.empty(), Optional.empty()),
                    new StreamSessionDetails.AudioTrack(
                        Optional.of("ja"), Optional.of("Commentary"))))
            .build();
    var failures =
        Stream.concat(
            Stream.of(
                new PlaybackSessionFailure.OutputMismatch(),
                new PlaybackSessionFailure.InvalidSpecification(),
                new PlaybackSessionFailure.DolbyVisionConversionFailed(),
                new PlaybackSessionFailure.FirstSegmentOpenedLate(),
                new PlaybackSessionFailure.FixedFormatFailed(PlaybackFormatFailure.DECODE_ERROR),
                new PlaybackSessionFailure.AttemptsExhausted(),
                new PlaybackSessionFailure.StartupFailed()),
            creationRejections().map(PlaybackSessionFailure.CreationRejected::new));
    return Stream.concat(
        Stream.of(
            new PlaybackSessionDetails.FormatAttempt.Pending(streamSessionId),
            new PlaybackSessionDetails.FormatAttempt.Ready(
                streamSession().delivery(directPlay).build())),
        failures.map(
            failure -> new PlaybackSessionDetails.FormatAttempt.Failed(streamSessionId, failure)));
  }

  @ParameterizedTest
  @MethodSource("formatAttempts")
  @DisplayName("Should read back the format attempt when the change travels as a message")
  void shouldReadBackTheFormatAttemptWhenTheChangeTravelsAsAMessage(
      PlaybackSessionDetails.FormatAttempt attempt) {
    var change = change(playbackSession().currentFormatAttempt(attempt).build()).build();

    assertThat(travelled(change)).isEqualTo(change);
  }

  static Stream<Consumer<PlaybackSessionProto.PlaybackSessionChanged.Builder>> unreadable() {
    return Stream.of(
        PlaybackSessionProto.PlaybackSessionChanged.Builder::clearPassport,
        message -> message.getPassportBuilder().clearAccountId(),
        message -> message.getPassportBuilder().clearProfileId(),
        PlaybackSessionProto.PlaybackSessionChanged.Builder::clearAuthSessionId,
        PlaybackSessionProto.PlaybackSessionChanged.Builder::clearHouseholdId,
        message -> message.getPlaybackSessionBuilder().getReadyBuilder().clearMediaEnd(),
        message -> message.getPlaybackSessionBuilder().getReadyBuilder().setSignedDecisions(""),
        message ->
            message.getPlaybackSessionBuilder().getReadyBuilder().setUploadBudgetUseValue(99),
        message -> message.getPlaybackSessionBuilder().setRequestedChoiceValue(99),
        message -> message.getPlaybackSessionBuilder().setFormatChangeValue(99),
        message -> message.getPlaybackSessionBuilder().clearCurrentFormatAttempt(),
        message ->
            message
                .getPlaybackSessionBuilder()
                .getFailedBuilder()
                .setStreamSessionId(UUID.randomUUID().toString()),
        message ->
            message
                .getPlaybackSessionBuilder()
                .getFailedBuilder()
                .setStreamSessionId(UUID.randomUUID().toString())
                .getCreationRejectedBuilder(),
        message -> message.getPlaybackSessionBuilder().getReadyBuilder().clearDelivery(),
        message ->
            message
                .getPlaybackSessionBuilder()
                .getReadyBuilder()
                .getHlsBuilder()
                .setTranscodeModeValue(99));
  }

  @ParameterizedTest
  @MethodSource("unreadable")
  @DisplayName(
      "Should refuse a message when it leaves out a required part or names an unknown value")
  void shouldRefuseAMessageWhenItLeavesOutARequiredPartOrNamesAnUnknownValue(
      Consumer<PlaybackSessionProto.PlaybackSessionChanged.Builder> change) {
    var ready =
        new PlaybackSessionDetails.FormatAttempt.Ready(
            streamSession().delivery(hlsWithEveryValue()).build());
    var message =
        PlaybackSessionMessages.toMessage(
            UUID.randomUUID(),
            change(playbackSession().currentFormatAttempt(ready).build()).build())
            .toBuilder();
    change.accept(message);
    var built = message.build();

    assertThatThrownBy(() -> PlaybackSessionMessages.fromMessage(built))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // Such a server instance has no upload budget (ADR 0120).
  @Test
  @DisplayName(
      "Should read the upload budget as off when an older server instance leaves out its use")
  void shouldReadTheUploadBudgetAsOffWhenAnOlderServerInstanceLeavesOutItsUse() {
    var session = streamSession().delivery(hlsWithEveryValue());
    var ready = new PlaybackSessionDetails.FormatAttempt.Ready(session.build());
    var change = change(playbackSession().currentFormatAttempt(ready).build()).build();
    var message = PlaybackSessionMessages.toMessage(UUID.randomUUID(), change).toBuilder();
    message.getPlaybackSessionBuilder().getReadyBuilder().clearUploadBudgetUse();

    var read = PlaybackSessionMessages.fromMessage(message.build());

    assertThat(read.details().currentFormatAttempt())
        .isEqualTo(
            new PlaybackSessionDetails.FormatAttempt.Ready(
                session.uploadBudgetUse(UploadBudgetUse.BUDGET_OFF).build()));
  }

  private static Stream<CreateStreamSessionRejection> creationRejections() {
    return Stream.of(
        new CreateStreamSessionRejection.TranscodeCapacityUnavailable(),
        new CreateStreamSessionRejection.MediaFileNotFound(UUID.randomUUID()),
        new CreateStreamSessionRejection.NoEligibleVideoFormat(),
        new CreateStreamSessionRejection.ProbeNotReady(),
        new CreateStreamSessionRejection.ProbeFailed(ProbeError.RESULT_TOO_LARGE),
        new CreateStreamSessionRejection.FrameRateUnknown(),
        new CreateStreamSessionRejection.InvalidPictureSize(),
        new CreateStreamSessionRejection.NoMediaSegments(),
        new CreateStreamSessionRejection.StartPositionOutOfRange(),
        new CreateStreamSessionRejection.StreamUrlTooLong());
  }

  private static PlaybackSessionChange travelled(PlaybackSessionChange change) {
    try {
      return PlaybackSessionMessages.fromMessage(
          PlaybackSessionProto.PlaybackSessionChanged.parseFrom(
              PlaybackSessionMessages.toMessage(UUID.randomUUID(), change).toByteArray()));
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A written change did not parse", e);
    }
  }

  private static PlaybackSessionChange.PlaybackSessionChangeBuilder change(
      PlaybackSessionDetails details) {
    return PlaybackSessionChange.builder()
        .owner(
            PlaybackAuthority.builder()
                .authSessionId(UUID.randomUUID())
                .accountId(UUID.randomUUID())
                .householdId(UUID.randomUUID())
                .profileId(UUID.randomUUID())
                .build())
        .details(details)
        .replacementSubtitleTracks(List.of());
  }

  private static PlaybackSessionDetails.PlaybackSessionDetailsBuilder playbackSession() {
    return PlaybackSessionDetails.builder()
        .id(UUID.randomUUID())
        .formatAttemptCount(2)
        .maximumFormatAttempts(5)
        .requestedChoice(VideoQuality.ORIGINAL)
        .playbackChoice(VideoQuality.FULL_HD_1080P)
        .formatChange(Optional.empty())
        .formatChangeCause(Optional.empty())
        .offeredChoices(List.of())
        .imageSubtitleTracks(List.of())
        .currentFormatAttempt(new PlaybackSessionDetails.FormatAttempt.Pending(UUID.randomUUID()))
        .decisions(List.of())
        .trackSwitchFailure(Optional.empty());
  }

  private static StreamSessionDetails.StreamSessionDetailsBuilder streamSession() {
    return StreamSessionDetails.builder()
        .id(UUID.randomUUID())
        .ownerProfileId(UUID.randomUUID())
        .mediaEnd(Duration.ofSeconds(7_200, 125_000_000))
        .signedDecisions("signed.decisions")
        .videoRange(VideoRange.HLG)
        .uploadBudgetUse(UploadBudgetUse.COUNTED)
        .startPosition(Optional.of(Duration.ofSeconds(95, 500_000_000)))
        .subtitleTracks(List.of(subtitleTrack().build()))
        .pgsDocuments(List.of(new PgsDocument(4, 6)))
        .fonts(
            List.of(
                new StreamSessionDetails.Font(7, Optional.of("arial.ttf"), Optional.of("font/ttf")),
                new StreamSessionDetails.Font(8, Optional.empty(), Optional.empty())))
        .audioSelection(
            Optional.of(new StreamSessionDetails.AudioSelection(2, true, Optional.of("English"))));
  }

  private static StreamSessionDetails.Hls hlsWithEveryValue() {
    return StreamSessionDetails.Hls.builder()
        .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
        .replacementAudioTracks(
            List.of(
                ReplacementAudioTrack.builder()
                    .position(1)
                    .name("English TrueHD")
                    .languageTag(Optional.of("en"))
                    .mediaEnd(Duration.ofSeconds(7_199, 875_000_000))
                    .build(),
                ReplacementAudioTrack.builder()
                    .position(3)
                    .name("Track 4")
                    .languageTag(Optional.empty())
                    .mediaEnd(Duration.ofSeconds(7_200))
                    .build()))
        .normalEnd(Optional.of(Duration.ofSeconds(7_100, 250_000_000)))
        .startingSubtitleRendition(Optional.of(subtitleTrack().build()))
        .burnedInSubtitleTrackPosition(OptionalInt.of(5))
        .build();
  }

  private static StreamSessionDetails.SubtitleTrack.SubtitleTrackBuilder subtitleTrack() {
    return StreamSessionDetails.SubtitleTrack.builder()
        .number(2)
        .position(1)
        .name("English Forced")
        .language(Optional.of("en"))
        .forced(true)
        .originalDocument(Optional.of(OriginalDocumentFormat.ASS));
  }

  private static StreamSessionDetails.ReplacementSubtitleTrack.ReplacementSubtitleTrackBuilder
      replacementSubtitleTrack() {
    return StreamSessionDetails.ReplacementSubtitleTrack.builder()
        .position(9)
        .name("German")
        .language(Optional.of("de"))
        .forced(false)
        .preferred(true);
  }

  private static PlaybackDecision decision(int formatAttempt) {
    var video =
        VideoFormat.builder()
            .codec("h264")
            .width(1920)
            .height(1080)
            .frameRate(OptionalDouble.of(24))
            .bitrate(OptionalLong.empty())
            .videoRange(VideoRange.SDR)
            .dolbyVision(false)
            .build();
    return PlaybackDecision.builder()
        .formatAttempt(formatAttempt)
        .streamSessionId(UUID.randomUUID())
        .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.ENCODE, video, video))
        .audio(Optional.empty())
        .reasons(List.of())
        .videoCapabilityEntryRefusals(List.of())
        .build();
  }
}
