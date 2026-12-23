package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.domain.streaming.VideoFormatConstraint.COPY_OR_ENCODE;
import static com.streamarr.server.domain.streaming.VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE;
import static com.streamarr.server.domain.streaming.VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;
import static com.streamarr.server.domain.streaming.VideoFormatConstraint.ENCODE_ONLY;
import static com.streamarr.server.domain.streaming.VideoQuality.AUTO;
import static com.streamarr.server.domain.streaming.VideoQuality.ORIGINAL;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.ACCEPTED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.NO_SWITCH;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.PLAYBACK_SESSION_FAILED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.STREAM_SESSION_FAILED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.STREAM_SESSION_REFUSED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Answer.THROWS;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.AN_INVALID_SPECIFICATION;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_COPY_OUTPUT_MISMATCH;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_CREATION_THAT_NO_WORKER_RUNS;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_CREATION_THAT_THROWS;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_FAILED_DOLBY_VISION_CONVERSION;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_HARDWARE_ENCODER_FAILURE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.A_REFUSED_CREATION;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.COPIED_AUDIO_WITHOUT_SAMPLES;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.COPIED_VIDEO_WITHOUT_SAMPLES;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Failure.THE_CLIENTS_FORMAT_ERROR;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Moment.AFTER_THE_FIRST_SEGMENT;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Moment.AFTER_THE_SWITCH_ANSWERED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Moment.BEFORE_THE_SWITCH;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Moment.WHILE_THE_SWITCH_STARTS;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.AV1_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.COPY_WITH_DOLBY_VISION_STRIPPED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.DIRECT_PLAY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.DOLBY_VISION_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.H264_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.HEVC_PQ_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Output.HEVC_SDR_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Role.A_LATER_ONE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Role.THE_CURRENT;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Role.THE_FIRST;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Role.THE_REPLACED;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Role.THE_SWITCHS;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Track.A_TRACK_CHOSEN_SINCE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Track.NO_SWITCHED_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Track.THE_CHOSEN_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.Track.THE_EARLIER_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.AUDIO_AFTER_AN_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.AUDIO_BESIDE_A_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.AUDIO_BESIDE_A_COPY_THAT_FOUND_THE_END;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.AUDIO_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.AUDIO_FROM_DIRECT_PLAY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.IMAGE_BESIDE_A_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.IMAGE_BESIDE_A_COPY_THAT_FOUND_THE_END;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.IMAGE_BESIDE_A_DOLBY_VISION_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.NONE_DURING_AN_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.NONE_DURING_AN_HDR_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.NONE_DURING_A_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.NONE_DURING_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_AFTER_AN_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_AFTER_AN_HDR_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_BESIDE_A_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_BESIDE_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_BESIDE_A_DOLBY_VISION_COPY;
import static com.streamarr.server.services.streaming.playbacksession.FailuresAroundATrackSwitchTest.TrackSwitch.TEXT_FROM_DIRECT_PLAY;
import static com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange.AUDIO_TRACK_SWITCHED;
import static com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange.COPY_FAILED;
import static com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange.DOLBY_VISION_STRIPPED;
import static com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange.STARTED_WITH_ENCODE;
import static com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins what the playback session does today for each failure before, during and after a track
 * switch. A row that pins a wrong behaviour names the pull request of epic #1102 that fixes it.
 */
@Tag("UnitTest")
@DisplayName("Failures Around A Track Switch Tests")
class FailuresAroundATrackSwitchTest {

  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final Duration FOUND_END = Duration.ofSeconds(98);
  private static final Duration VIDEO_END = Duration.ofSeconds(100);
  private static final int ENGLISH_AUDIO = 0;
  private static final int FRENCH_AUDIO = 1;
  private static final int TEXT_TRACK = 0;
  private static final int IMAGE_TRACK = 1;
  private static final String VARIANT = "default";
  private static final EncodeFormat PQ_10_BIT = EncodeFormat.hdr(VideoRange.PQ);

  // English and French audio at indexes 1 and 2, then a text track and a PGS track.
  private static final MediaProbe PROBE =
      defaultProbeBuilder()
          .duration(Duration.ofSeconds(130))
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("ac3").index(2).language(Optional.of("fre")).build(),
                  subtitleStream("subrip", 3),
                  subtitleStream("hdmv_pgs_subtitle", 4)))
          .build();
  private static final SubtitleRendition ENGLISH_TEXT =
      SubtitleRendition.builder()
          .trackNumber(0)
          .position(TEXT_TRACK)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.empty())
          .build();
  private static final CreateStreamSessionRejection NO_CAPACITY =
      new CreateStreamSessionRejection.TranscodeCapacityUnavailable();

  private static final Learned NOTHING_LEARNED = Learned.builder().build();
  private static final Optional<Duration> NO_END = Optional.empty();
  private static final Optional<Duration> THE_VIDEOS_END = Optional.of(VIDEO_END);
  private static final Optional<Duration> THE_FOUND_END = Optional.of(FOUND_END);

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final List<CreateStreamSessionCommand> creations = new ArrayList<>();
  private final PlaybackSessionService playback = playbackServiceBuilder(streams).build();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private final SubtitleTrackSwitcher switcher =
      new SubtitleTrackSwitcher(
          playback, new ReplacementSubtitleTracks((_, _) -> stored, mediaFiles));
  private Row row;
  private StartPlaybackSessionCommand start;
  private PlaybackSessionSnapshot started;
  private UUID firstId;
  private UUID replacedId;
  private UUID switchsId;

  @ParameterizedTest(name = "{0}")
  @MethodSource({
    "withoutATrackSwitch",
    "textSubtitleSwitches",
    "imageSubtitleSwitches",
    "audioSwitches",
    "copyFailuresHandledAsAnOutputMismatch"
  })
  @DisplayName(
      "Should leave the playback session as its row pins when the row's failures meet its track"
          + " switch")
  void shouldLeaveThePlaybackSessionAsItsRowPinsWhenTheRowsFailuresMeetItsTrackSwitch(Row pinned) {
    var answer = run(pinned);

    assertThat(observe(answer)).isEqualTo(pinned.expected());
  }

  // The playback session handles a copied variant that ran short and a segment over the cap as it
  // handles a copy output mismatch, so each runs again every row of a lone copy output mismatch
  // that it can meet.
  private static Stream<Row> copyFailuresHandledAsAnOutputMismatch() {
    return Stream.of(
            withoutATrackSwitch(), textSubtitleSwitches(), imageSubtitleSwitches(), audioSwitches())
        .flatMap(Function.identity())
        .filter(row -> row.failsOnlyWith(Failure.A_COPY_OUTPUT_MISMATCH))
        .flatMap(row ->
            Stream.of(Failure.A_COPIED_VARIANT_THAT_RAN_SHORT, Failure.A_SEGMENT_OVER_THE_CAP)
                .map(failure -> row.replacing(Failure.A_COPY_OUTPUT_MISMATCH, failure)))
        .filter(twin -> !twin.runsShortBeforeAMediaSegment());
  }

  // A closed playback session plays nothing that the snapshot of a row could show, so these two
  // cases stand beside the table. The switch answers as if the playback session had stayed open.
  @Test
  @DisplayName(
      "Should answer the refusal when the playback session closes as the stream session of a"
          + " switch beside a copy is refused")
  void shouldAnswerTheRefusalWhenThePlaybackSessionClosesAsTheSwitchsStreamSessionIsRefused() {
    startTheSwitchThatTheViewerClosesAsItsStreamSessionStarts();
    streams.rejectNextCreation(NO_CAPACITY);

    var answer = answerOf(switchSubtitles(OptionalInt.of(TEXT_TRACK)));

    assertThat(answer).isEqualTo(STREAM_SESSION_REFUSED);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should throw only the creation's failure when the playback session closes as the creation"
          + " of a switch beside a copy throws")
  void shouldThrowOnlyTheCreationsFailureWhenThePlaybackSessionClosesAsTheSwitchsCreationThrows() {
    startTheSwitchThatTheViewerClosesAsItsStreamSessionStarts();
    var dropped = new IllegalStateException("The worker connection dropped");
    streams.whileNextSessionStarts(() -> {
      throw dropped;
    });

    assertThatThrownBy(() -> switchSubtitles(OptionalInt.of(TEXT_TRACK)))
        .isSameAs(dropped)
        .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());
    assertThat(streams.getAllSessions()).isEmpty();
  }

  private void startTheSwitchThatTheViewerClosesAsItsStreamSessionStarts() {
    startThePlaybackSession(row(TEXT_BESIDE_A_COPY));
    replacedId = currentId();
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_TEXT));
    streams.shapeSessionsByCommand((command, session) -> {
      streams.shapeSessionsByCommand(this::shaped);
      playback.close(playbackRequest(started, start));
      return shaped(command, session);
    });
  }

  private static Stream<Row> withoutATrackSwitch() {
    return Stream.of(
        row(NONE_DURING_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(NONE_DURING_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(NONE_DURING_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, COPY, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(NONE_DURING_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(NONE_DURING_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(NONE_DURING_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(THE_FIRST, COPY, NO_SWITCHED_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(NONE_DURING_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(NONE_DURING_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(NONE_DURING_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(NONE_DURING_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, AV1_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(NONE_DURING_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(NONE_DURING_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, H264_ENCODE, NO_SWITCHED_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(NONE_DURING_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, AV1_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .excludedCodecFamily("h264")
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(NONE_DURING_AN_HDR_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, HEVC_PQ_ENCODE, NO_SWITCHED_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("hevc"))
                    .heldToSoftwareCodecFamily("hevc")
                    .build(),
                THE_VIDEOS_END),
        row(NONE_DURING_AN_HDR_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, HEVC_SDR_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .excludedEncodeFormat(PQ_10_BIT)
                    .heldToSoftwareCodecFamily("hevc")
                    .build(),
                THE_VIDEOS_END),
        row(NONE_DURING_AN_HDR_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_CURRENT, BEFORE_THE_SWITCH)
            .answers(NO_SWITCH)
            .plays(A_LATER_ONE, HEVC_PQ_ENCODE, NO_SWITCHED_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("hevc"))
                    .streamEndingEarly(1)
                    .heldToSoftwareCodecFamily("hevc")
                    .build(),
                THE_VIDEOS_END));
  }

  private static Stream<Row> textSubtitleSwitches() {
    return Stream.of(
        row(TEXT_BESIDE_A_COPY)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(THROWS)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(TEXT_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY_WITH_DOLBY_VISION_STRIPPED, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL, DOLBY_VISION_STRIPPED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY_WITH_DOLBY_VISION_STRIPPED, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL, DOLBY_VISION_STRIPPED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY_WITH_DOLBY_VISION_STRIPPED, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL, DOLBY_VISION_STRIPPED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DOLBY_VISION_COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, DOLBY_VISION_COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, DOLBY_VISION_COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY_WITH_DOLBY_VISION_STRIPPED, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL, DOLBY_VISION_STRIPPED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, DOLBY_VISION_COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(THROWS)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(TEXT_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_AFTER_AN_ENCODE)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, AV1_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.StartupFailed())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .fails(AN_INVALID_SPECIFICATION, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .fails(AN_INVALID_SPECIFICATION, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, AV1_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(TEXT_AFTER_AN_HDR_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, HEVC_PQ_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("hevc"))
                    .heldToSoftwareCodecFamily("hevc")
                    .build(),
                THE_VIDEOS_END),
        row(TEXT_AFTER_AN_HDR_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, HEVC_SDR_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .excludedEncodeFormat(PQ_10_BIT)
                    .heldToSoftwareCodecFamily("hevc")
                    .build(),
                THE_VIDEOS_END));
  }

  private static Stream<Row> imageSubtitleSwitches() {
    return Stream.of(
        row(IMAGE_BESIDE_A_COPY)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .thenTheViewerTurnsSubtitlesOff()
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, A_TRACK_CHOSEN_SINCE)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .thenTheViewerTurnsSubtitlesOff()
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, A_TRACK_CHOSEN_SINCE)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(THROWS)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .thenTheViewerTurnsSubtitlesOff()
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, A_TRACK_CHOSEN_SINCE)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(IMAGE_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .thenTheViewerTurnsSubtitlesOff()
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY_WITH_DOLBY_VISION_STRIPPED, A_TRACK_CHOSEN_SINCE)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .thenTheViewerTurnsSubtitlesOff()
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY_WITH_DOLBY_VISION_STRIPPED, A_TRACK_CHOSEN_SINCE)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(
                COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(IMAGE_BESIDE_A_DOLBY_VISION_COPY)
            .fails(A_FAILED_DOLBY_VISION_CONVERSION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, SUBTITLE_TRACK_SWITCHED)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, AV1_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.StartupFailed())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.SUBTITLE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END));
  }

  private static Stream<Row> audioSwitches() {
    return Stream.of(
        row(AUDIO_FROM_DIRECT_PLAY)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(THROWS)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, DIRECT_PLAY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(AUDIO_FROM_DIRECT_PLAY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(THROWS)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(THE_REPLACED, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_EARLIER_TRACK)
            .spends(1)
            .shows(ORIGINAL, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(ENCODE_ONLY, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, COPY, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, COPY_FAILED)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().streamEndingEarly(0).build(), THE_VIDEOS_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_VIDEO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(A_COPY_OUTPUT_MISMATCH, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(AUDIO_BESIDE_A_COPY_THAT_FOUND_THE_END)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, COPY, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(ORIGINAL)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_FOUND_END),
        row(AUDIO_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, AUDIO_TRACK_SWITCHED, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, AV1_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, Learned.builder().streamEndingEarly(1).build(), NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_FIRST, BEFORE_THE_SWITCH)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(DIRECT_PLAY_OR_COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_REFUSED_CREATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_REFUSED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_CREATION_THAT_NO_WORKER_RUNS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_CREATION_THAT_THROWS, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(PLAYBACK_SESSION_FAILED)
            .endsWith(new PlaybackSessionFailure.StartupFailed())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, WHILE_THE_SWITCH_STARTS)
            .answers(STREAM_SESSION_FAILED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_CURRENT, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_EARLIER_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE, SwitchedTrack.AUDIO)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_SWITCH_ANSWERED)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, AV1_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY, Learned.builder().excludedCodecFamily("h264").build(), THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(2)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                COPY_OR_ENCODE, Learned.builder().streamEndingEarly(2).build(), THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .endsWith(new PlaybackSessionFailure.InvalidSpecification())
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(0)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_SWITCHS, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(A_LATER_ONE, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(
                ENCODE_ONLY,
                Learned.builder()
                    .softwareOnlyCodecFamily(Optional.of("h264"))
                    .heldToSoftwareCodecFamily("h264")
                    .build(),
                THE_VIDEOS_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(THE_CLIENTS_FORMAT_ERROR, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(COPIED_AUDIO_WITHOUT_SAMPLES, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(AN_INVALID_SPECIFICATION, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END),
        row(AUDIO_AFTER_AN_ENCODE)
            .fails(A_HARDWARE_ENCODER_FAILURE, THE_REPLACED, AFTER_THE_FIRST_SEGMENT)
            .answers(ACCEPTED)
            .plays(THE_SWITCHS, H264_ENCODE, THE_CHOSEN_TRACK)
            .spends(1)
            .shows(AUTO, STARTED_WITH_ENCODE)
            .keepsLive(1)
            .lastCommand(COPY_OR_ENCODE, NOTHING_LEARNED, NO_END));
  }

  // The harness: one playback session per row, every step on the test's thread.

  private Answer run(Row pinned) {
    startThePlaybackSession(pinned);
    failAt(Moment.BEFORE_THE_SWITCH);
    if (row.trackSwitch.kind == SwitchKind.NONE) {
      return Answer.NO_SWITCH;
    }

    replacedId = currentId();
    var answer = requestTheSwitch();
    failAt(Moment.AFTER_THE_SWITCH_ANSWERED);
    if (row.failsAt(Moment.AFTER_THE_FIRST_SEGMENT)) {
      playback.onMediaSegmentStored(
          new MediaSegmentStoredEvent(registrationOf(switchsId), "segment0.m4s"));
      failAt(Moment.AFTER_THE_FIRST_SEGMENT);
    }

    if (row.thenTurnsSubtitlesOff) {
      switcher.switchSubtitleTrack(
          switching(currentId()).subtitleTrackPosition(OptionalInt.empty()).build());
    }

    return answer;
  }

  private void startThePlaybackSession(Row pinned) {
    row = pinned;
    streams.shapeSessionsByCommand(this::shaped);
    start = startCommand();
    var file = buildMatchedMediaFile(UUID.randomUUID());
    file.setId(start.mediaFileId());
    mediaFiles.save(file);
    started = acceptedPlayback(playback.start(start));
    firstId = streamIdOf(started);
    if (row.trackSwitch.file == File.A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS) {
      streams
          .findSession(firstId)
          .orElseThrow()
          .tryMarkShortCopy(new ShortCopy(15, FOUND_END, true));
    }
  }

  private StartPlaybackSessionCommand startCommand() {
    var command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build());
    if (row.trackSwitch.kind == SwitchKind.SUBTITLES_OFF) {
      command.subtitleTrackPosition(OptionalInt.of(IMAGE_TRACK));
    }

    return command.build();
  }

  private Answer requestTheSwitch() {
    if (row.has(Failure.A_REFUSED_CREATION)) {
      streams.rejectNextCreation(NO_CAPACITY);
    }

    streams.whileNextSessionStarts(() -> {
      switchsId = creations.getLast().registration().streamSessionId();
      failAt(Moment.WHILE_THE_SWITCH_STARTS);
      throwWhenTheCreationFails();
    });
    try {
      return switch (row.trackSwitch.kind) {
        case TEXT_SUBTITLE -> {
          stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_TEXT));
          yield answerOf(switchSubtitles(OptionalInt.of(TEXT_TRACK)));
        }
        case IMAGE_SUBTITLE -> answerOf(switchSubtitles(OptionalInt.of(IMAGE_TRACK)));
        case SUBTITLES_OFF -> answerOf(switchSubtitles(OptionalInt.empty()));
        case AUDIO -> audioAnswerOf(playback.switchAudioTrack(audioSwitch()));
        case NONE -> Answer.NO_SWITCH;
      };
    } catch (IllegalStateException _) {
      return Answer.THROWS;
    } finally {
      streams.whileNextSessionStarts(() -> {});
    }
  }

  private void throwWhenTheCreationFails() {
    if (row.has(Failure.A_CREATION_THAT_NO_WORKER_RUNS)) {
      throw new TranscodeException("No connected transcode worker can run this variant");
    }

    if (row.has(Failure.A_CREATION_THAT_THROWS)) {
      throw new IllegalStateException("The worker connection dropped");
    }
  }

  private Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitles(
      OptionalInt subtitleTrackPosition) {
    return switcher.switchSubtitleTrack(
        switching(replacedId).subtitleTrackPosition(subtitleTrackPosition).build());
  }

  private SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder switching(
      UUID streamSessionId) {
    return SwitchPlaybackSubtitleTrackCommand.builder()
        .playbackSessionId(started.playbackSessionId())
        .streamSessionId(streamSessionId)
        .identity(start.identity())
        .position(VIEWER_POSITION);
  }

  private SwitchPlaybackAudioTrackCommand audioSwitch() {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(started.playbackSessionId())
        .streamSessionId(replacedId)
        .identity(start.identity())
        .audioTrackPosition(FRENCH_AUDIO)
        .position(VIEWER_POSITION)
        .build();
  }

  private void failAt(Moment moment) {
    for (var timed : row.failures) {
      if (timed.moment() == moment) {
        fail(timed.failure(), idOf(timed.target()));
      }
    }
  }

  private UUID idOf(Role target) {
    return switch (target) {
      case THE_FIRST -> firstId;
      case THE_REPLACED -> replacedId;
      case THE_SWITCHS -> switchsId;
      case THE_CURRENT -> currentId();
      case A_LATER_ONE ->
          throw new IllegalArgumentException("A row names a stream session by role");
    };
  }

  private void fail(Failure failure, UUID id) {
    switch (failure) {
      case THE_CLIENTS_FORMAT_ERROR ->
          playback.reportFormatFailure(
              ReportPlaybackFormatFailureCommand.builder()
                  .playbackSessionId(started.playbackSessionId())
                  .streamSessionId(id)
                  .identity(start.identity())
                  .reason(PlaybackFormatFailure.DECODE_ERROR)
                  .build());
      case A_COPY_OUTPUT_MISMATCH ->
          playback.onVideoCopyOutputMismatch(
              new VideoCopyOutputMismatchEvent(registrationOf(id), UUID.randomUUID(), VARIANT));
      case A_COPIED_VARIANT_THAT_RAN_SHORT -> {
        playback.onMediaSegmentStored(
            new MediaSegmentStoredEvent(registrationOf(id), "segment0.m4s"));
        playback.onCopiedVariantRanShort(
            new CopiedVariantRanShortEvent(registrationOf(id), UUID.randomUUID(), VARIANT));
      }
      case COPIED_AUDIO_WITHOUT_SAMPLES ->
          playback.onCopiedStreamsWithoutSamples(withoutSamples(id, audioStreamOf(id), false));
      case COPIED_VIDEO_WITHOUT_SAMPLES ->
          playback.onCopiedStreamsWithoutSamples(withoutSamples(id, 0, true));
      case A_FAILED_DOLBY_VISION_CONVERSION ->
          playback.onDolbyVisionConversionFailed(
              new DolbyVisionConversionFailedEvent(registrationOf(id), UUID.randomUUID(), VARIANT));
      case AN_INVALID_SPECIFICATION -> terminal(id, TranscodeFailure.INVALID_SPECIFICATION);
      case A_SEGMENT_OVER_THE_CAP -> terminal(id, TranscodeFailure.SEGMENT_CAP_EXCEEDED);
      case A_HARDWARE_ENCODER_FAILURE ->
          playback.onRequestedVariantHardwareEncoderFailed(
              new RequestedVariantHardwareEncoderFailedEvent(registrationOf(id), VARIANT));
      case A_REFUSED_CREATION, A_CREATION_THAT_NO_WORKER_RUNS, A_CREATION_THAT_THROWS -> {
        // The switch's creation itself fails: see requestTheSwitch.
      }
    }
  }

  private CopiedStreamsWithoutSamplesEvent withoutSamples(UUID id, int streamIndex, boolean video) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(registrationOf(id))
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(VARIANT)
        .streamIndexes(Set.of(streamIndex))
        .namesCopiedVideoOrMultiplexedTrack(video)
        .build();
  }

  // A stream session copies its audio track's stream, the track's position plus one.
  private int audioStreamOf(UUID id) {
    return commandOf(id).audioTrackPosition().orElse(ENGLISH_AUDIO) + 1;
  }

  private CreateStreamSessionCommand commandOf(UUID id) {
    return creations.stream()
        .filter(creation -> creation.registration().streamSessionId().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private StreamSessionRegistration registrationOf(UUID id) {
    return commandOf(id).registration();
  }

  private void terminal(UUID id, TranscodeFailure failure) {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(registrationOf(id))
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(VARIANT)
            .failure(failure)
            .build());
  }

  // Each stream session plays the best output that its command allows the file, as a stream
  // decision would for a client that plays the file's own output best.
  private StreamSession.StreamSessionBuilder shaped(
      CreateStreamSessionCommand command, StreamSession.StreamSessionBuilder session) {
    creations.add(command);

    var output = outputFor(command);
    var audio = command.audioTrackPosition().orElse(ENGLISH_AUDIO);
    if (output == Output.DIRECT_PLAY) {
      return session
          .mediaProbe(PROBE)
          .delivery(StreamDelivery.DIRECT_PLAY)
          .sourceContainer(SourceContainer.MATROSKA)
          .directPlayAudioTrackPosition(OptionalInt.of(audio));
    }

    var decision = decisionOf(output);
    return session
        .mediaProbe(PROBE.withSessionAudioTrackAt(audio))
        .subtitles(stored)
        .fixedMediaEnd(latestEndOf(command).or(() -> THE_VIDEOS_END))
        .transcodeDecision(decision.toBuilder().audioDelivery(renditions(decision, audio)).build());
  }

  private Output outputFor(CreateStreamSessionCommand command) {
    var best = row.trackSwitch.file.best;
    if (command.subtitleTrackChoice().equals(new SubtitleTrackChoice.AtPosition(IMAGE_TRACK))) {
      return drawingTheImageTrack(command);
    }

    if (theFileEncodes(command)) {
      return encodeFor(command);
    }

    return switch (command.videoFormatConstraint()) {
      case DIRECT_PLAY_OR_COPY_OR_ENCODE -> best;
      case COPY_OR_ENCODE -> best == Output.DIRECT_PLAY ? Output.COPY : best;
      case COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE ->
          switch (best) {
            case DOLBY_VISION_COPY -> Output.COPY_WITH_DOLBY_VISION_STRIPPED;
            case DIRECT_PLAY -> Output.COPY;
            default -> best;
          };
      case ENCODE_ONLY -> encodeFor(command);
    };
  }

  private Output drawingTheImageTrack(CreateStreamSessionCommand command) {
    return switch (encodeFor(command)) {
      case H264_ENCODE -> Output.H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK;
      case AV1_ENCODE -> Output.AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK;
      default -> throw new IllegalStateException("The table draws image tracks on SDR files only");
    };
  }

  private boolean theFileEncodes(CreateStreamSessionCommand command) {
    return switch (row.trackSwitch.file) {
      case A_COPY_WHOSE_EARLIER_TRACK_RETURNS_AS_AN_ENCODE ->
          creations.size() > 1 && !row.trackSwitch.kind.chooses(command);
      case A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY -> !command.streamsEndingEarly().isEmpty();
      case A_COPY,
          A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS,
          A_DOLBY_VISION_COPY,
          DIRECT_PLAY,
          AN_ENCODE,
          AN_HDR_ENCODE ->
          false;
    };
  }

  private Output encodeFor(CreateStreamSessionCommand command) {
    var hdr = row.trackSwitch.file == File.AN_HDR_ENCODE;
    var family =
        command
            .softwareContinuation()
            .map(SoftwareContinuation::codecFamily)
            .orElse(hdr ? "hevc" : "h264");
    if (command.excludedEncodeCodecFamilies().contains(family)) {
      return Output.AV1_ENCODE;
    }

    if (family.equals("h264")) {
      return Output.H264_ENCODE;
    }

    return hdr && !command.excludedEncodeFormats().contains(PQ_10_BIT)
        ? Output.HEVC_PQ_ENCODE
        : Output.HEVC_SDR_ENCODE;
  }

  private static TranscodeDecision decisionOf(Output output) {
    return switch (output) {
      case COPY, DIRECT_PLAY -> remuxDecisionBuilder().build();
      case DOLBY_VISION_COPY -> keepingDolbyVision();
      case COPY_WITH_DOLBY_VISION_STRIPPED ->
          remuxDecisionBuilder()
              .videoBitstreamRewrites(List.of(BitstreamRewrite.STRIP_DOLBY_VISION))
              .build();
      case H264_ENCODE -> encode("h264").build();
      case H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK ->
          encode("h264").burnedInSubtitle(PROBE.burnedInSubtitleAt(IMAGE_TRACK)).build();
      case HEVC_PQ_ENCODE -> encode("hevc").videoEncodeFormat(PQ_10_BIT).build();
      case HEVC_SDR_ENCODE -> encode("hevc").build();
      case AV1_ENCODE -> encode("av1").build();
      case AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK ->
          encode("av1").burnedInSubtitle(PROBE.burnedInSubtitleAt(IMAGE_TRACK)).build();
    };
  }

  // An encode copies the audio beside the video that it encodes, so its audio can lack samples.
  private static TranscodeDecision.TranscodeDecisionBuilder encode(String codecFamily) {
    return fullTranscodeDecision(codecFamily).toBuilder()
        .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
        .audioDecision(remuxDecisionBuilder().build().audioDecision());
  }

  // A profile 8.1 copy keeps Dolby Vision on its PQ base.
  private static TranscodeDecision keepingDolbyVision() {
    var range =
        new VideoDynamicRange(
            CompatibleBase.PQ,
            Presence.ABSENT,
            new DolbyVision.Present(Optional.empty(), Presence.PRESENT));
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
            .dynamicRange(range)
            .build();
    return remuxDecisionBuilder()
        .videoSource(Optional.of(facts))
        .videoDolbyVisionOutput(
            Optional.of(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_8_1, 6)))
        .build();
  }

  // The stream session plays the chosen audio track as its default rendition and lists the other
  // as a replacement audio track (ADR 0043).
  private static SessionAudioDelivery renditions(TranscodeDecision decision, int audio) {
    var played = audio + 1;
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(played)
        .renditions(List.of(new AudioRendition(played, decision.audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(3 - played))
        .build();
  }

  // What the row observes.

  private Expected observe(Answer answer) {
    var snapshot = playback.access(playbackRequest(started, start)).orElseThrow();
    var last = creations.getLast();
    return Expected.builder()
        .answer(answer)
        .playing(playingOf(snapshot.currentFormatAttempt()))
        .formatAttemptsSpent(snapshot.formatAttemptCount())
        .shown(
            new Shown(
                snapshot.playbackChoice(), snapshot.formatChange(), snapshot.trackSwitchFailure()))
        .liveStreamSessions(streams.getAllSessions().size())
        .lastCommand(
            new LastCommand(
                last.videoFormatConstraint(),
                Learned.builder()
                    .excludedCodecFamilies(last.excludedEncodeCodecFamilies())
                    .excludedEncodeFormats(last.excludedEncodeFormats())
                    .softwareOnlyCodecFamily(
                        last.softwareContinuation().map(SoftwareContinuation::codecFamily))
                    .heldToSoftwareCodecFamilies(last.excludedHardwareEncodeCodecFamilies())
                    .streamsEndingEarly(last.streamsEndingEarly())
                    .build(),
                latestEndOf(last)))
        .build();
  }

  // A stream session ends at its fixed end, and never past the found end.
  private static Optional<Duration> latestEndOf(CreateStreamSessionCommand command) {
    return Stream.concat(command.fixedMediaEnd().stream(), command.foundMediaEnd().stream())
        .min(Comparator.naturalOrder());
  }

  private Playing playingOf(PlaybackFormatAttempt attempt) {
    return switch (attempt) {
      case PlaybackFormatAttempt.Ready(var session) ->
          new Plays(roleOf(session.getStreamSessionId()), outputOf(session), trackOf(session));
      case PlaybackFormatAttempt.Pending(var registration) ->
          new Starts(roleOf(registration.streamSessionId()));
      case PlaybackFormatAttempt.Failed(var _, var reason) -> new Ended(reason);
    };
  }

  private Role roleOf(UUID id) {
    if (id.equals(switchsId)) {
      return Role.THE_SWITCHS;
    }

    if (id.equals(replacedId)) {
      return Role.THE_REPLACED;
    }

    return id.equals(firstId) ? Role.THE_FIRST : Role.A_LATER_ONE;
  }

  private static Output outputOf(StreamSession session) {
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return Output.DIRECT_PLAY;
    }

    var decision = session.getTranscodeDecision();
    if (decision.transcodeMode().copiesVideo()) {
      return copyOf(decision);
    }

    if (decision.burnedInSubtitle().isPresent()) {
      return decision.videoCodecFamily().equals("h264")
          ? Output.H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK
          : Output.AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK;
    }

    return switch (decision.videoCodecFamily()) {
      case "h264" -> Output.H264_ENCODE;
      case "hevc" ->
          decision.videoEncodeFormat().equals(PQ_10_BIT)
              ? Output.HEVC_PQ_ENCODE
              : Output.HEVC_SDR_ENCODE;
      default -> Output.AV1_ENCODE;
    };
  }

  private static Output copyOf(TranscodeDecision decision) {
    if (decision.videoDolbyVisionOutput().isPresent()) {
      return Output.DOLBY_VISION_COPY;
    }

    return decision.videoBitstreamRewrites().contains(BitstreamRewrite.STRIP_DOLBY_VISION)
        ? Output.COPY_WITH_DOLBY_VISION_STRIPPED
        : Output.COPY;
  }

  private Track trackOf(StreamSession session) {
    if (row.trackSwitch.kind == SwitchKind.NONE) {
      return Track.NO_SWITCHED_TRACK;
    }

    var command = commandOf(session.getStreamSessionId());
    if (row.trackSwitch.kind.chooses(command)) {
      return Track.THE_CHOSEN_TRACK;
    }

    return row.trackSwitch.kind.sameTrack(command, creations.getFirst())
        ? Track.THE_EARLIER_TRACK
        : Track.A_TRACK_CHOSEN_SINCE;
  }

  private UUID currentId() {
    return streamIdOf(playback.access(playbackRequest(started, start)).orElseThrow());
  }

  private static UUID streamIdOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().streamSessionId();
  }

  private static Answer answerOf(
      Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> outcome) {
    return outcome.fold(
        _ -> Answer.ACCEPTED,
        rejections ->
            switch (rejections.getFirst()) {
              case SubtitleTrackSwitchRejection.PlaybackSessionClosed _ ->
                  Answer.PLAYBACK_SESSION_CLOSED;
              case SubtitleTrackSwitchRejection.StreamSessionReplaced _ ->
                  Answer.STREAM_SESSION_REPLACED;
              case SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted _ ->
                  Answer.TRACK_NOT_SERVED;
              case SubtitleTrackSwitchRejection.StreamSessionFailed _ ->
                  Answer.STREAM_SESSION_FAILED;
              case SubtitleTrackSwitchRejection.StreamSessionRefused _ ->
                  Answer.STREAM_SESSION_REFUSED;
              case SubtitleTrackSwitchRejection.PlaybackSessionFailed _ ->
                  Answer.PLAYBACK_SESSION_FAILED;
            });
  }

  private static Answer audioAnswerOf(
      Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> outcome) {
    return outcome.fold(
        _ -> Answer.ACCEPTED,
        rejections ->
            switch (rejections.getFirst()) {
              case AudioTrackSwitchRejection.PlaybackSessionClosed _ ->
                  Answer.PLAYBACK_SESSION_CLOSED;
              case AudioTrackSwitchRejection.StreamSessionReplaced _ ->
                  Answer.STREAM_SESSION_REPLACED;
              case AudioTrackSwitchRejection.AudioTrackNotInFile _,
                  AudioTrackSwitchRejection.AudioRenditionNotFound(),
                  AudioTrackSwitchRejection.AudioTrackEnded _ ->
                  Answer.TRACK_NOT_SERVED;
              case AudioTrackSwitchRejection.StreamSessionFailed _ -> Answer.STREAM_SESSION_FAILED;
              case AudioTrackSwitchRejection.StreamSessionRefused _ ->
                  Answer.STREAM_SESSION_REFUSED;
              case AudioTrackSwitchRejection.PlaybackSessionFailed _ ->
                  Answer.PLAYBACK_SESSION_FAILED;
            });
  }

  private static StreamInfo subtitleStream(String codec, int index) {
    return StreamInfo.builder()
        .index(index)
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"))
        .build();
  }

  // The row type.

  private static Row row(TrackSwitch trackSwitch) {
    return new Row(trackSwitch);
  }

  /** The track switch of a row, and the file that its playback session plays. */
  enum TrackSwitch {
    NONE_DURING_A_COPY("no track switch during a copy", SwitchKind.NONE, File.A_COPY),
    NONE_DURING_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY(
        "no track switch during a copy that encodes once a stream ends early",
        SwitchKind.NONE,
        File.A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY),
    NONE_DURING_AN_ENCODE("no track switch during an encode", SwitchKind.NONE, File.AN_ENCODE),
    NONE_DURING_AN_HDR_ENCODE(
        "no track switch during an HDR encode", SwitchKind.NONE, File.AN_HDR_ENCODE),
    TEXT_BESIDE_A_COPY(
        "a text subtitle switch beside a copy", SwitchKind.TEXT_SUBTITLE, File.A_COPY),
    TEXT_BESIDE_A_COPY_THAT_FOUND_THE_END(
        "a text subtitle switch beside a copy that found where the media ends",
        SwitchKind.TEXT_SUBTITLE,
        File.A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS),
    TEXT_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES(
        "a text subtitle switch beside a copy whose earlier track returns as an encode",
        SwitchKind.TEXT_SUBTITLE,
        File.A_COPY_WHOSE_EARLIER_TRACK_RETURNS_AS_AN_ENCODE),
    TEXT_BESIDE_A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY(
        "a text subtitle switch beside a copy that encodes once a stream ends early",
        SwitchKind.TEXT_SUBTITLE,
        File.A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY),
    TEXT_BESIDE_A_DOLBY_VISION_COPY(
        "a text subtitle switch beside a Dolby Vision copy",
        SwitchKind.TEXT_SUBTITLE,
        File.A_DOLBY_VISION_COPY),
    TEXT_FROM_DIRECT_PLAY(
        "a text subtitle switch from direct play", SwitchKind.TEXT_SUBTITLE, File.DIRECT_PLAY),
    TEXT_AFTER_AN_ENCODE(
        "a text subtitle switch that ends an encode first",
        SwitchKind.TEXT_SUBTITLE,
        File.AN_ENCODE),
    TEXT_AFTER_AN_HDR_ENCODE(
        "a text subtitle switch that ends an HDR encode first",
        SwitchKind.TEXT_SUBTITLE,
        File.AN_HDR_ENCODE),
    IMAGE_BESIDE_A_COPY(
        "an image subtitle switch beside a copy", SwitchKind.IMAGE_SUBTITLE, File.A_COPY),
    IMAGE_BESIDE_A_COPY_THAT_FOUND_THE_END(
        "an image subtitle switch beside a copy that found where the media ends",
        SwitchKind.IMAGE_SUBTITLE,
        File.A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS),
    IMAGE_BESIDE_A_DOLBY_VISION_COPY(
        "an image subtitle switch beside a Dolby Vision copy",
        SwitchKind.IMAGE_SUBTITLE,
        File.A_DOLBY_VISION_COPY),
    OFF_WHILE_AN_ENCODE_DRAWS_AN_IMAGE_TRACK(
        "subtitles turned off while an encode draws an image track",
        SwitchKind.SUBTITLES_OFF,
        File.A_COPY),
    AUDIO_FROM_DIRECT_PLAY("an audio switch from direct play", SwitchKind.AUDIO, File.DIRECT_PLAY),
    AUDIO_BESIDE_A_COPY(
        "an audio switch to a replacement audio track beside a copy",
        SwitchKind.AUDIO,
        File.A_COPY),
    AUDIO_BESIDE_A_COPY_THAT_FOUND_THE_END(
        "an audio switch to a replacement audio track beside a copy that found where the media"
            + " ends",
        SwitchKind.AUDIO,
        File.A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS),
    AUDIO_BESIDE_A_COPY_WHOSE_EARLIER_TRACK_ENCODES(
        "an audio switch to a replacement audio track beside a copy whose earlier track returns as"
            + " an encode",
        SwitchKind.AUDIO,
        File.A_COPY_WHOSE_EARLIER_TRACK_RETURNS_AS_AN_ENCODE),
    AUDIO_AFTER_AN_ENCODE(
        "an audio switch to a replacement audio track that ends an encode first",
        SwitchKind.AUDIO,
        File.AN_ENCODE);

    private final String phrase;
    private final SwitchKind kind;
    private final File file;

    TrackSwitch(String phrase, SwitchKind kind, File file) {
      this.phrase = phrase;
      this.kind = kind;
      this.file = file;
    }
  }

  /** What the file plays best when a command allows every output. */
  enum File {
    A_COPY(Output.COPY),
    A_COPY_THAT_FOUND_WHERE_THE_MEDIA_ENDS(Output.COPY),
    A_COPY_WHOSE_EARLIER_TRACK_RETURNS_AS_AN_ENCODE(Output.COPY),
    A_COPY_THAT_ENCODES_ONCE_A_STREAM_ENDS_EARLY(Output.COPY),
    A_DOLBY_VISION_COPY(Output.DOLBY_VISION_COPY),
    DIRECT_PLAY(Output.DIRECT_PLAY),
    AN_ENCODE(Output.H264_ENCODE),
    AN_HDR_ENCODE(Output.HEVC_PQ_ENCODE);

    private final Output best;

    File(Output best) {
      this.best = best;
    }
  }

  enum SwitchKind {
    NONE,
    TEXT_SUBTITLE,
    IMAGE_SUBTITLE,
    SUBTITLES_OFF,
    AUDIO;

    boolean chooses(CreateStreamSessionCommand command) {
      return switch (this) {
        case NONE -> false;
        case TEXT_SUBTITLE ->
            command.subtitleTrackChoice().equals(new SubtitleTrackChoice.AtPosition(TEXT_TRACK));
        case IMAGE_SUBTITLE ->
            command.subtitleTrackChoice().equals(new SubtitleTrackChoice.AtPosition(IMAGE_TRACK));
        case SUBTITLES_OFF -> command.subtitleTrackChoice().equals(new SubtitleTrackChoice.Off());
        case AUDIO -> command.audioTrackPosition().equals(OptionalInt.of(FRENCH_AUDIO));
      };
    }

    boolean sameTrack(CreateStreamSessionCommand command, CreateStreamSessionCommand first) {
      return switch (this) {
        case AUDIO -> command.audioTrackPosition().equals(first.audioTrackPosition());
        case NONE, TEXT_SUBTITLE, IMAGE_SUBTITLE, SUBTITLES_OFF ->
            command.subtitleTrackChoice().equals(first.subtitleTrackChoice());
      };
    }
  }

  enum Failure {
    THE_CLIENTS_FORMAT_ERROR("the client's format error"),
    A_COPY_OUTPUT_MISMATCH("a copy output mismatch"),
    A_COPIED_VARIANT_THAT_RAN_SHORT("a copied variant that ran short"),
    COPIED_AUDIO_WITHOUT_SAMPLES("copied audio without samples"),
    COPIED_VIDEO_WITHOUT_SAMPLES("copied video without samples"),
    A_FAILED_DOLBY_VISION_CONVERSION("a failed Dolby Vision conversion"),
    AN_INVALID_SPECIFICATION("an invalid specification"),
    A_SEGMENT_OVER_THE_CAP("a segment over the cap"),
    A_HARDWARE_ENCODER_FAILURE("a hardware encoder failure"),
    A_REFUSED_CREATION("a refused creation"),
    A_CREATION_THAT_NO_WORKER_RUNS("a creation that no worker runs"),
    A_CREATION_THAT_THROWS("a creation that throws");

    private final String phrase;

    Failure(String phrase) {
      this.phrase = phrase;
    }
  }

  enum Moment {
    BEFORE_THE_SWITCH("before the switch"),
    WHILE_THE_SWITCH_STARTS("while the switch's stream session starts"),
    AFTER_THE_SWITCH_ANSWERED("after the switch answered"),
    AFTER_THE_FIRST_SEGMENT("after the switch's first media segment");

    private final String phrase;

    Moment(String phrase) {
      this.phrase = phrase;
    }
  }

  enum Answer {
    NO_SWITCH,
    ACCEPTED,
    STREAM_SESSION_FAILED,
    STREAM_SESSION_REFUSED,
    TRACK_NOT_SERVED,
    STREAM_SESSION_REPLACED,
    PLAYBACK_SESSION_FAILED,
    PLAYBACK_SESSION_CLOSED,
    THROWS
  }

  /** A stream session that a failure names, or that plays at the end of a row. */
  enum Role {
    THE_FIRST("the first stream session"),
    THE_REPLACED("the replaced stream session"),
    THE_SWITCHS("the switch's stream session"),
    THE_CURRENT("the stream session that plays then"),
    A_LATER_ONE("a later stream session");

    private final String phrase;

    Role(String phrase) {
      this.phrase = phrase;
    }
  }

  enum Output {
    DIRECT_PLAY,
    COPY,
    DOLBY_VISION_COPY,
    COPY_WITH_DOLBY_VISION_STRIPPED,
    H264_ENCODE,
    H264_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK,
    HEVC_PQ_ENCODE,
    HEVC_SDR_ENCODE,
    AV1_ENCODE,
    AV1_ENCODE_THAT_DRAWS_THE_IMAGE_TRACK
  }

  enum Track {
    NO_SWITCHED_TRACK,
    THE_CHOSEN_TRACK,
    THE_EARLIER_TRACK,
    A_TRACK_CHOSEN_SINCE
  }

  sealed interface Playing {}

  record Plays(Role role, Output output, Track track) implements Playing {}

  record Starts(Role role) implements Playing {}

  record Ended(PlaybackSessionFailure reason) implements Playing {}

  record Shown(
      VideoQuality playbackChoice,
      Optional<PlaybackFormatChange> formatChange,
      Optional<SwitchedTrack> trackSwitchFailure) {}

  @Builder
  record Learned(
      @Singular Set<String> excludedCodecFamilies,
      @Singular Set<EncodeFormat> excludedEncodeFormats,
      @NonNull Optional<String> softwareOnlyCodecFamily,
      @Singular Set<String> heldToSoftwareCodecFamilies,
      @Singular("streamEndingEarly") Set<Integer> streamsEndingEarly) {

    // Lombok builder default — its generated setter assigns it
    @SuppressWarnings({"java:S1068", "java:S9438"})
    static class LearnedBuilder {
      private Optional<String> softwareOnlyCodecFamily = Optional.empty();
    }
  }

  record LastCommand(
      VideoFormatConstraint videoFormatConstraint, Learned learned, Optional<Duration> latestEnd) {}

  @Builder(toBuilder = true)
  record Expected(
      @NonNull Answer answer,
      @NonNull Playing playing,
      int formatAttemptsSpent,
      @NonNull Shown shown,
      int liveStreamSessions,
      @NonNull LastCommand lastCommand) {}

  record TimedFailure(Failure failure, Role target, Moment moment) {}

  /** A row reads as one sentence: its track switch, then each failure, then what follows. */
  static final class Row {
    private final TrackSwitch trackSwitch;
    private final List<TimedFailure> failures = new ArrayList<>();
    private final Expected.ExpectedBuilder expected;
    private boolean thenTurnsSubtitlesOff;
    private Optional<String> wrongUntil = Optional.empty();

    private Row(TrackSwitch trackSwitch) {
      this(trackSwitch, Expected.builder());
    }

    private Row(TrackSwitch trackSwitch, Expected.ExpectedBuilder expected) {
      this.trackSwitch = trackSwitch;
      this.expected = expected;
    }

    Row fails(Failure failure, Role target, Moment moment) {
      failures.add(new TimedFailure(failure, target, moment));
      return this;
    }

    Row thenTheViewerTurnsSubtitlesOff() {
      thenTurnsSubtitlesOff = true;
      return this;
    }

    Row answers(Answer answer) {
      expected.answer(answer);
      return this;
    }

    Row plays(Role role, Output output, Track track) {
      expected.playing(new Plays(role, output, track));
      return this;
    }

    Row starts(Role role) {
      expected.playing(new Starts(role));
      return this;
    }

    Row endsWith(PlaybackSessionFailure reason) {
      expected.playing(new Ended(reason));
      return this;
    }

    Row spends(int formatAttempts) {
      expected.formatAttemptsSpent(formatAttempts);
      return this;
    }

    Row shows(VideoQuality playbackChoice) {
      expected.shown(new Shown(playbackChoice, Optional.empty(), Optional.empty()));
      return this;
    }

    Row shows(VideoQuality playbackChoice, PlaybackFormatChange formatChange) {
      expected.shown(new Shown(playbackChoice, Optional.of(formatChange), Optional.empty()));
      return this;
    }

    Row shows(VideoQuality playbackChoice, SwitchedTrack trackSwitchFailure) {
      expected.shown(new Shown(playbackChoice, Optional.empty(), Optional.of(trackSwitchFailure)));
      return this;
    }

    Row shows(
        VideoQuality playbackChoice,
        PlaybackFormatChange formatChange,
        SwitchedTrack trackSwitchFailure) {
      expected.shown(
          new Shown(playbackChoice, Optional.of(formatChange), Optional.of(trackSwitchFailure)));
      return this;
    }

    Row keepsLive(int streamSessions) {
      expected.liveStreamSessions(streamSessions);
      return this;
    }

    Row lastCommand(VideoFormatConstraint constraint, Learned learned, Optional<Duration> end) {
      expected.lastCommand(new LastCommand(constraint, learned, end));
      return this;
    }

    // The pull request of epic #1102 whose fix changes this row, and what the row then pins.
    Row wrongUntilPullRequest(int pullRequest, String rightBehaviour) {
      wrongUntil = Optional.of("wrong until pull request " + pullRequest + ": " + rightBehaviour);
      return this;
    }

    // The same row and expectation, with every occurrence of one failure replaced by another.
    Row replacing(Failure failure, Failure replacement) {
      var twin = new Row(trackSwitch, expected().toBuilder());
      for (var timed : failures) {
        var named = timed.failure();
        if (named == failure) {
          named = replacement;
        }

        twin.fails(named, timed.target(), timed.moment());
      }

      twin.thenTurnsSubtitlesOff = thenTurnsSubtitlesOff;
      twin.wrongUntil = wrongUntil;
      return twin;
    }

    Expected expected() {
      return expected.build();
    }

    boolean has(Failure failure) {
      return failures.stream().anyMatch(timed -> timed.failure() == failure);
    }

    boolean failsOnlyWith(Failure failure) {
      return !thenTurnsSubtitlesOff && failures.size() == 1 && has(failure);
    }

    // A copy runs short only after it stores a media segment, and the switch's stream session
    // stores its first one at the switch's first media segment.
    boolean runsShortBeforeAMediaSegment() {
      return failures.stream()
          .anyMatch(timed ->
              timed.failure() == Failure.A_COPIED_VARIANT_THAT_RAN_SHORT
                  && timed.target() == Role.THE_SWITCHS
                  && timed.moment() != Moment.AFTER_THE_FIRST_SEGMENT);
    }

    boolean failsAt(Moment moment) {
      return failures.stream().anyMatch(timed -> timed.moment() == moment);
    }

    @Override
    public String toString() {
      var sentence = new StringBuilder(trackSwitch.phrase);
      if (!failures.isEmpty()) {
        sentence.append(": ");
      }

      sentence.append(
          failures.stream()
              .map(timed ->
                  timed.failure().phrase
                      + " of "
                      + timed.target().phrase
                      + " "
                      + timed.moment().phrase)
              .collect(Collectors.joining(", then ")));
      if (thenTurnsSubtitlesOff) {
        sentence.append(", then the viewer turns subtitles off");
      }

      wrongUntil.ifPresent(wrong -> sentence.append(" [").append(wrong).append("]"));
      return sentence.toString();
    }
  }
}
