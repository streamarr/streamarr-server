package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Issue #508's replacement: the viewer's subtitle choice replaces the stream session inside the
 * playback session with one that serves the stored extraction. Each stream session starts on the
 * extraction that is stored then, as the HLS streaming service starts it.
 */
@Tag("UnitTest")
@DisplayName("Subtitle Track Switch Tests")
class SubtitleTrackSwitchTest {

  private static final SubtitleRendition ENGLISH = rendition(0, "English");
  private static final SubtitleRendition FRENCH = rendition(1, "French");
  private static final SubtitleRendition FRENCH_AFTER_AN_IMAGE_TRACK =
      SubtitleRendition.builder()
          .trackNumber(1)
          .position(2)
          .name(new RenditionName("French", Set.of()))
          .languageTag(Optional.empty())
          .build();
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final Duration ENGLISH_END = Duration.ofSeconds(118);
  private static final int FRENCH_AUDIO = 1;
  private static final int ENGLISH_STREAM_INDEX = 1;
  private static final int FRENCH_STREAM_INDEX = 2;
  private static final MediaProbe ENGLISH_AND_FRENCH =
      defaultProbeBuilder()
          .streams(
              List.of(
                  audioStreamBuilder("aac").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("aac").index(2).language(Optional.of("fra")).build()))
          .build();
  private static final UnaryOperator<StreamSession.StreamSessionBuilder> AS_DIRECT_PLAY =
      session -> session.delivery(StreamDelivery.DIRECT_PLAY).sourceContainer(SourceContainer.MP4);

  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private StartPlaybackSessionCommand command = startPlaybackBuilder().build();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final List<CreateStreamSessionCommand> creations = new ArrayList<>();
  private Executor laterFormatAttempts = Runnable::run;
  private final List<PlaybackFormatAttempt> readAtEachChange = new ArrayList<>();
  private final List<List<UUID>> liveAtEachChange = new ArrayList<>();
  private Optional<Runnable> onceTheLastStreamSessionIsReady = Optional.empty();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .eventPublisher(this::afterThePlaybackSessionChanges)
          .executor(start -> laterFormatAttempts.execute(start))
          .build();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final SubtitleTrackSwitcher switcher =
      new SubtitleTrackSwitcher(
          playback, new ReplacementSubtitleTracks((_, _) -> readStored(), mediaFiles));
  private UnaryOperator<StreamSession.StreamSessionBuilder> nextShape = session -> session;
  private Runnable whileTheNextStreamSessionStarts = () -> {};
  private Runnable whileTheStoredExtractionIsRead = () -> {};

  @BeforeEach
  void startEachStreamSessionOnTheExtractionStoredThen() {
    streams.shapeSessionsByCommand((creation, session) -> {
      creations.add(creation);
      var mediaFile = buildMatchedMediaFile(UUID.randomUUID());
      mediaFile.setId(creation.mediaFileId());
      mediaFiles.save(mediaFile);
      var interleaved = whileTheNextStreamSessionStarts;
      whileTheNextStreamSessionStarts = () -> {};
      interleaved.run();
      var shape = nextShape;
      nextShape = unshaped -> unshaped;
      return shape.apply(session.subtitles(stored));
    });
  }

  @Test
  @DisplayName(
      "Should replace the stream session with one that serves the stored extraction when the"
          + " viewer switches subtitle tracks")
  void shouldReplaceTheStreamSessionWithOneThatServesTheStoredExtractionWhenTheViewerSwitches() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);

    var switched = accepted(switchTo(started, OptionalInt.of(1)));

    var replacement = streamSessionOf(switched);
    assertThat(replacement.getSessionId()).isNotEqualTo(streamIdOf(started));
    assertThat(replacement.getSubtitles().renditions()).containsExactly(ENGLISH, FRENCH);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(liveStreamSessions()).containsExactly(replacement.getSessionId());
  }

  @Test
  @DisplayName(
      "Should announce a subtitle switch only after the replaced stream session ended when the"
          + " replacement starts")
  void shouldAnnounceASwitchOnlyAfterTheReplacedStreamSessionEndedWhenTheReplacementStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(liveAtEachChange.getLast()).containsExactly(streamIdOf(switched));
  }

  @Test
  @DisplayName(
      "Should announce a subtitle switch when the cleanup of the replaced stream session fails with"
          + " an error")
  void shouldAnnounceASubtitleSwitchWhenTheCleanupOfTheReplacedStreamSessionFailsWithAnError() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    streams.beforeNextDestroy(() -> {
      throw new LinkageError("The cleanup is unavailable");
    });
    var english = OptionalInt.of(0);

    assertThatThrownBy(() -> switchTo(started, english)).isInstanceOf(LinkageError.class);

    assertThat(readAtEachChange.getLast())
        .isEqualTo(current(started).currentFormatAttempt())
        .isNotEqualTo(started.currentFormatAttempt());
  }

  // The fixture allows two format attempts, so a switch that spent one would leave none for the
  // failure that follows.
  @Test
  @DisplayName("Should count no format attempt when the viewer switches subtitle tracks")
  void shouldCountNoFormatAttemptWhenTheViewerSwitchesSubtitleTracks() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(started, OptionalInt.of(0)));
    storeTheFirstMediaSegmentOf(switched);

    failTheCopyOf(switched);

    var recovered = current(started);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
  }

  @Test
  @DisplayName("Should play the chosen subtitle track in every later format attempt")
  void shouldPlayTheChosenSubtitleTrackInEveryLaterFormatAttempt() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));
    storeTheFirstMediaSegmentOf(switched);

    failTheCopyOf(switched);

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
  }

  // A stream session that serves text renditions lets the player hide them, and no stream session
  // burns a subtitle in yet, so turning subtitles off replaces none.
  @Test
  @DisplayName("Should keep the stream session when the viewer turns subtitles off")
  void shouldKeepTheStreamSessionWhenTheViewerTurnsSubtitlesOff() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(started, OptionalInt.empty()));

    assertThat(streamIdOf(switched)).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should start no subtitle track in later format attempts when the viewer turned subtitles"
          + " off after a switch")
  void
      shouldStartNoSubtitleTrackInLaterFormatAttemptsWhenTheViewerTurnedSubtitlesOffAfterASwitch() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));
    accepted(switchTo(switched, OptionalInt.empty()));

    failTheCopyOf(switched);

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().subtitleTrackChoice()).isEqualTo(new SubtitleTrackChoice.Off());
  }

  @Test
  @DisplayName(
      "Should refuse turning subtitles off with the current playback session when the switch"
          + " names a replaced stream session")
  void shouldRefuseTurningSubtitlesOffWithTheCurrentPlaybackSessionWhenItNamesAReplacedOne() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));

    var late = rejectionOf(switchTo(started, OptionalInt.empty()));

    assertThat(late).isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionReplaced(switched));
  }

  @Test
  @DisplayName(
      "Should keep the chosen subtitle track when the viewer turns subtitles off for a stream"
          + " session that is not current")
  void shouldKeepTheChosenSubtitleTrackWhenTheViewerTurnsSubtitlesOffForAnEarlierStreamSession() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));

    switchTo(started, OptionalInt.empty());
    storeTheFirstMediaSegmentOf(switched);
    failTheCopyOf(switched);

    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
  }

  // The replacement lacks the track once the stored extraction lost it, so the replaced stream
  // session plays on with the choice that it had before the switch.
  @Test
  @DisplayName(
      "Should keep the earlier subtitle choice when the viewer turns subtitles off while a"
          + " replacement starts")
  void shouldKeepTheEarlierSubtitleChoiceWhenTheViewerTurnsSubtitlesOffWhileAReplacementStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts =
        () -> {
          accepted(switchTo(started, OptionalInt.empty()));
          storeExtraction(ENGLISH);
        };

    var outcome = switchTo(started, OptionalInt.of(1));
    failTheCopyOf(started);

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  // The encode ends before its replacement starts, so a client can name the pending replacement.
  @Test
  @DisplayName(
      "Should keep the chosen subtitle track when the viewer turns subtitles off while the"
          + " replacement of an encoding stream session starts")
  void shouldKeepTheChosenSubtitleTrackWhenSubtitlesAreTurnedOffWhileAnEncodesReplacementStarts() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts =
        () ->
            accepted(
                switcher.switchSubtitleTrack(
                    switchCommand(encoding)
                        .streamSessionId(creations.getLast().registration().streamSessionId())
                        .subtitleTrackPosition(OptionalInt.empty())
                        .build()));
    var switched = accepted(switchTo(encoding, OptionalInt.of(1)));

    failTheHardwareEncoderOf(registrationOf(switched));

    assertThat(creations).hasSize(4);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
  }

  @Test
  @DisplayName(
      "Should refuse turning subtitles off as closed when another caller names the playback"
          + " session")
  void shouldRefuseTurningSubtitlesOffAsClosedWhenAnotherCallerNamesThePlaybackSession() {
    var started = acceptedPlayback(playback.start(command));
    var otherCaller =
        identityFor(defaultPlaybackAuthorityBuilder().profileId(UUID.randomUUID()).build());

    var outcome =
        switcher.switchSubtitleTrack(
            switchCommand(started)
                .identity(otherCaller)
                .subtitleTrackPosition(OptionalInt.empty())
                .build());
    failTheCopyOf(started);

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  @Test
  @DisplayName("Should refuse a subtitle track when no subtitle extraction is stored")
  void shouldRefuseASubtitleTrackWhenNoSubtitleExtractionIsStored() {
    var started = acceptedPlayback(playback.start(command));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(1);
  }

  // The extraction holds the text tracks at positions 0 and 2, and the probe holds no image track
  // at position 1.
  @Test
  @DisplayName(
      "Should refuse a position between the extracted text tracks when the probe holds no image"
          + " track there")
  void shouldRefuseAPositionBetweenTheExtractedTextTracksWhenTheProbeHoldsNoImageTrackThere() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH_AFTER_AN_IMAGE_TRACK);

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should start the replacement on the text track at the chosen position when an image track"
          + " comes before it")
  void shouldStartTheReplacementOnTheTextTrackAtTheChosenPositionWhenAnImageTrackComesBeforeIt() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH_AFTER_AN_IMAGE_TRACK);

    accepted(switchTo(started, OptionalInt.of(2)));

    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(2));
  }

  @Test
  @DisplayName("Should refuse a subtitle track that the stored extraction does not hold")
  void shouldRefuseASubtitleTrackThatTheStoredExtractionDoesNotHold() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var outcome = switchTo(started, OptionalInt.of(7));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(1);
  }

  // An HLS stream session that started on the extraction plays each text track as a rendition,
  // so the player switches to it without the server.
  @Test
  @DisplayName("Should keep the stream session when it already serves the chosen subtitle track")
  void shouldKeepTheStreamSessionWhenItAlreadyServesTheChosenSubtitleTrack() {
    storeExtraction(ENGLISH);
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(streamIdOf(switched)).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should start the next format attempt on the chosen subtitle track when the stream session"
          + " already served it")
  void shouldStartTheNextFormatAttemptOnTheChosenSubtitleTrackWhenTheStreamSessionServedIt() {
    storeExtraction(ENGLISH, FRENCH);
    var started = acceptedPlayback(playback.start(command));
    var kept = accepted(switchTo(started, OptionalInt.of(1)));
    var creationsBeforeTheFailure = creations.size();

    failTheCopyOf(kept);

    assertThat(streamIdOf(kept)).isEqualTo(streamIdOf(started));
    assertThat(creationsBeforeTheFailure).isOne();
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
  }

  @Test
  @DisplayName(
      "Should refuse the switch with the current playback session when the client names a stream"
          + " session that is not current")
  void shouldRefuseTheSwitchWithTheCurrentPlaybackSessionWhenTheClientNamesAnotherStreamSession() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var refused =
        rejectionOf(
            switcher.switchSubtitleTrack(
                switchCommand(started).streamSessionId(UUID.randomUUID()).build()));

    assertThat(refused).isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionReplaced(started));
    assertThat(creations).hasSize(1);
  }

  // A second switch finds the first one's replacement still starting.
  @Test
  @DisplayName("Should start one replacement when a second switch arrives while the first starts")
  void shouldStartOneReplacementWhenASecondSwitchArrivesWhileTheFirstStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var second = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts =
        () -> second.set(accepted(switchTo(started, OptionalInt.of(1))));

    var first = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(streamIdOf(second.get())).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(2);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(first));
  }

  @Test
  @DisplayName(
      "Should move a direct-play stream session to HLS when the viewer switches subtitle tracks")
  void shouldMoveADirectPlayStreamSessionToHlsWhenTheViewerSwitchesSubtitleTracks() {
    nextShape = AS_DIRECT_PLAY;
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(streamSessionOf(started).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(streamSessionOf(switched).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(switched.decisions().getLast().reasons())
        .contains(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
  }

  // A copy failed before the switch, so the replacement may not try the copy again.
  @Test
  @DisplayName("Should keep encoding when the replaced stream session encoded after a failed copy")
  void shouldKeepEncodingWhenTheReplacedStreamSessionEncodedAfterAFailedCopy() {
    var started = acceptedPlayback(playback.start(command));
    failTheCopyOf(started);
    var encoding = current(started);
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));

    assertThat(creations.get(1).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(switched.formatAttemptCount()).isEqualTo(2);
    assertThat(streamSessionOf(switched).getSubtitles().renditions()).containsExactly(ENGLISH);
  }

  // The hardware encoder failed before the switch, so the replacement may not try it again.
  @Test
  @DisplayName(
      "Should keep the software encoder when the replaced stream session continued on it after a"
          + " hardware encoder failure")
  void shouldKeepTheSoftwareEncoderWhenTheReplacedStreamSessionContinuedOnIt() {
    nextShape = session -> session.transcodeDecision(fullTranscodeDecision("h264"));
    var started = acceptedPlayback(playback.start(command));
    failTheHardwareEncoderOf(registrationOf(started));
    var continued = current(started);
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(continued, OptionalInt.of(0)));

    assertThat(creations.get(1).softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should play Auto with SUBTITLE_TRACK_SWITCHED when the replacement of an Original direct"
          + " play encodes")
  void shouldPlayAutoWithSubtitleTrackSwitchedWhenTheReplacementOfAnOriginalDirectPlayEncodes() {
    var started = startOriginalDirectPlay();
    storeExtraction(ENGLISH);
    nextShape = session -> session.transcodeDecision(fullTranscodeDecision("h264"));

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(started.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
  }

  @Test
  @DisplayName("Should keep Original when the replacement of an Original direct play copies")
  void shouldKeepOriginalWhenTheReplacementOfAnOriginalDirectPlayCopies() {
    var started = startOriginalDirectPlay();
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.formatChange()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should play Auto with SUBTITLE_TRACK_SWITCHED when the return to the earlier subtitle choice"
          + " from an Original copy encodes")
  void
      shouldPlayAutoWithSubtitleTrackSwitchedWhenTheReturnToTheEarlierChoiceFromAnOriginalCopyEncodes() {
    command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(started, OptionalInt.of(0)));
    nextShape = session -> session.transcodeDecision(fullTranscodeDecision("h264"));

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(switched)));

    var returned = current(started);
    assertThat(streamSessionOf(returned).getTranscodeDecision().transcodeMode().copiesVideo())
        .isFalse();
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(returned.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(returned.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
  }

  @Test
  @DisplayName("Should keep the replaced stream session playing when the replacement is refused")
  void shouldKeepTheReplacedStreamSessionPlayingWhenTheReplacementIsRefused() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(noCapacity);

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionRefused(noCapacity));
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  // The replacement would copy the source as the replaced stream session does, and the worker
  // fails that copy while the replacement starts. The failure's recovery takes the replacement's
  // place and plays the chosen track.
  @Test
  @DisplayName(
      "Should encode with the chosen track in place of the replacement when the worker fails the"
          + " replaced stream session's copy while the replacement starts")
  void shouldEncodeWithTheChosenTrackInPlaceOfTheReplacementWhenTheReplacedCopyFails() {
    command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);

    var recovered = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(0));
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
  }

  // The server starts a recovery on another thread, so the mutation answers while it starts.
  @Test
  @DisplayName(
      "Should answer with the recovery that still starts when the worker fails the replaced"
          + " stream session's copy while the replacement starts")
  void shouldAnswerWithTheRecoveryThatStillStartsWhenTheReplacedCopyFails() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var notYetStarted = new ArrayDeque<Runnable>();
    laterFormatAttempts = notYetStarted::add;
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);

    var answered = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(answered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(answered.formatAttemptCount()).isEqualTo(2);
    notYetStarted.remove().run();
    assertThat(streamSessionOf(current(started)).getSubtitles().renditions())
        .containsExactly(ENGLISH);
  }

  // A copy uses no hardware encoder, so the playback session ignores the worker's report that one
  // failed, during a switch as at any other time.
  @Test
  @DisplayName(
      "Should complete the switch with the chosen track when the worker reports a hardware encoder"
          + " failure of the replaced copy while the replacement starts")
  void shouldCompleteTheSwitchWhenTheWorkerReportsAHardwareEncoderFailureOfTheReplacedCopy() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> failTheHardwareEncoderOf(registrationOf(started));

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThatTheReplacementPlaysEnglish(switched);
  }

  @Test
  @DisplayName(
      "Should complete the switch with the chosen track when the worker reports a hardware encoder"
          + " failure of the replacement's copy while it starts")
  void shouldCompleteTheSwitchWhenTheWorkerReportsAHardwareEncoderFailureOfTheReplacementsCopy() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    streams.whileNextSessionStarts(
        () -> failTheHardwareEncoderOf(creations.getLast().registration()));

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThatTheReplacementPlaysEnglish(switched);
  }

  // A copy that found its normal end ends playback normally there, which wins over every failure
  // of that copy (ADR 0052), during a switch as at any other time.
  @Test
  @DisplayName(
      "Should complete the switch with the chosen track when the client reports a format error of"
          + " the replaced copy that found its normal end while the replacement starts")
  void shouldCompleteTheSwitchWhenTheClientReportsAFormatErrorOfACopyThatFoundItsNormalEnd() {
    var started = acceptedPlayback(playback.start(command));
    findTheNormalEndOf(started);
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> reportTheFormatFailureOf(started, streamIdOf(started));

    var switched = accepted(switchTo(started, OptionalInt.of(0)));

    assertThatTheReplacementPlaysEnglish(switched);
  }

  // The copy found its normal end after the worker failed it, so that failure recovers nothing
  // (ADR 0052), and the copy plays on without the chosen track.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the replaced copy when the copy finds its normal end"
          + " after the worker failed it while the replacement starts")
  void shouldRefuseTheSwitchWhenTheReplacedCopyFindsItsNormalEndAfterTheWorkerFailedIt() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () -> {
          failTheCopyOf(started);
          findTheNormalEndOf(started);
        };

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  // The replacement would copy the source as the replaced copy does, so the failure that ends
  // playback for the replaced copy ends it for the replacement too.
  @Test
  @DisplayName(
      "Should refuse the switch with the failure that ended playback when the worker fails the"
          + " replaced copy terminally while the replacement starts")
  void shouldRefuseTheSwitchWithTheFailureThatEndedPlaybackWhenTheReplacedCopyFailsTerminally() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () -> playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started)));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(
            new SubtitleTrackSwitchRejection.PlaybackSessionFailed(
                new PlaybackSessionFailure.InvalidSpecification()));
    assertThat(liveStreamSessions()).isEmpty();
  }

  // Ending the failed copy can take long, and no format attempt waits for the slot that it holds.
  @Test
  @DisplayName(
      "Should announce the end of playback and answer the switch while the failed copy still ends"
          + " when no format attempt follows it")
  void shouldAnnounceTheEndAndAnswerTheSwitchWhileTheFailedCopyStillEndsWhenNoneFollowsIt() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var queued = new ArrayDeque<Runnable>();
    laterFormatAttempts = queued::add;
    whileTheNextStreamSessionStarts =
        () -> playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started)));

    var outcome = switchTo(started, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.InvalidSpecification();
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThat(readAtEachChange.getLast())
        .isEqualTo(new PlaybackFormatAttempt.Failed(registrationOf(started), ended));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));

    queued.forEach(Runnable::run);
    assertThat(liveStreamSessions()).isEmpty();
  }

  // The refused stream session ends before the switch answers, so the copy can still fail then.
  @Test
  @DisplayName(
      "Should answer the switch with what ended playback when the copy fails for good while the"
          + " refused replacement ends")
  void shouldAnswerWithWhatEndedPlaybackWhenTheCopyFailsForGoodWhileTheRefusedReplacementEnds() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    streams.beforeNextDestroy(
        () -> playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started))));

    var outcome = switchTo(started, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.InvalidSpecification();
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
  }

  // No stream session plays once playback ended, so no switch can play the chosen track.
  @ParameterizedTest(name = "{0}")
  @MethodSource("subtitleChoices")
  @DisplayName(
      "Should refuse the switch with the failure that ended playback when the viewer switches"
          + " subtitle tracks after playback ended")
  void shouldRefuseTheSwitchWithTheFailureThatEndedPlaybackWhenTheViewerSwitchesAfterItEnded(
      OptionalInt subtitleTrackPosition) {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started)));

    var outcome = switchTo(started, subtitleTrackPosition);

    assertThat(rejectionOf(outcome))
        .isEqualTo(
            new SubtitleTrackSwitchRejection.PlaybackSessionFailed(
                new PlaybackSessionFailure.InvalidSpecification()));
    assertThat(creations).hasSize(1);
  }

  private static Stream<Arguments> subtitleChoices() {
    return Stream.of(
        Arguments.of(Named.of("an extracted text track", OptionalInt.of(0))),
        Arguments.of(Named.of("subtitles off", OptionalInt.empty())));
  }

  @ParameterizedTest
  @EnumSource(FailuresArrive.class)
  @DisplayName(
      "Should end playback when the first of two failures of the stream session ends playback")
  void shouldEndPlaybackWhenTheFirstOfTwoFailuresOfTheStreamSessionEndsPlayback(
      FailuresArrive arrival) {
    var started = startCopyingOnOriginal();

    arrive(
        arrival,
        started,
        () -> {
          playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started)));
          failTheCopyOf(started);
        });

    assertThat(current(started).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.InvalidSpecification()));
    assertThat(liveStreamSessions()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(FailuresArrive.class)
  @DisplayName(
      "Should encode when the first of two failures of the stream session is a failed copy")
  void shouldEncodeWhenTheFirstOfTwoFailuresOfTheStreamSessionIsAFailedCopy(
      FailuresArrive arrival) {
    var started = startCopyingOnOriginal();

    arrive(
        arrival,
        started,
        () -> {
          failTheCopyOf(started);
          playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(started)));
        });

    var recovered = current(started);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
  }

  enum FailuresArrive {
    WITHOUT_A_TRACK_SWITCH,
    WHILE_A_TRACK_SWITCHS_STREAM_SESSION_STARTS
  }

  private PlaybackSessionSnapshot startCopyingOnOriginal() {
    command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    return acceptedPlayback(playback.start(command));
  }

  private void arrive(FailuresArrive arrival, PlaybackSessionSnapshot started, Runnable failures) {
    if (arrival == FailuresArrive.WITHOUT_A_TRACK_SWITCH) {
      failures.run();
      return;
    }

    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = failures;
    switchTo(started, OptionalInt.of(0));
  }

  // The player reported its timeline in the replaced stream session, which lets an ordinary
  // format attempt start at the beginning. This one completes the switch where the viewer is.
  @Test
  @DisplayName(
      "Should start at the viewer's position when a format attempt takes the replacement's place"
          + " after the player reported its timeline")
  void shouldStartAtTheViewersPositionWhenAFormatAttemptTakesTheReplacementsPlace() {
    var started = acceptedPlayback(playback.start(command));
    streamSessionOf(started).updatePlaybackState(90, PlaybackState.PLAYING);
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);

    accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
  }

  // The failed replacement's stream session is destroyed outside the playback session's lock, and
  // a second switch arrives then. The copy's failure must not be lost to it.
  @Test
  @DisplayName(
      "Should recover from the replaced copy's failure when a second switch arrives while the"
          + " failed replacement ends")
  void shouldRecoverFromTheReplacedCopysFailureWhenASecondSwitchArrivesWhileTheReplacementEnds() {
    command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts =
        () -> {
          failTheCopyOf(started);
          streams.beforeNextDestroy(() -> switchTo(started, OptionalInt.of(1)));
        };

    var recovered = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(0));
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
  }

  @Test
  @DisplayName(
      "Should announce the recovery of the replaced copy only after the failed replacement ended"
          + " when the copy fails while the replacement starts")
  void shouldAnnounceTheRecoveryOnlyAfterTheFailedReplacementEndedWhenTheReplacedCopyFails() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    laterFormatAttempts = new ArrayDeque<Runnable>()::add;
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);

    switchTo(started, OptionalInt.of(0));

    assertThat(readAtEachChange.getLast()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(liveAtEachChange.getLast()).containsExactly(streamIdOf(started));
  }

  // The recovery is reserved before the failed replacement's stream session is destroyed, so a
  // cleanup that throws cannot leave it reserved and never started.
  @Test
  @DisplayName(
      "Should recover from the replaced copy's failure when the cleanup of the failed replacement"
          + " throws")
  void shouldRecoverFromTheReplacedCopysFailureWhenTheCleanupOfTheFailedReplacementThrows() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () -> {
          failTheCopyOf(started);
          streams.failNextDestroy(creations.getLast().registration().streamSessionId());
        };

    var english = OptionalInt.of(0);

    assertThatThrownBy(() -> switchTo(started, english)).isInstanceOf(IllegalStateException.class);

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(streamIdOf(current(started)))
        .isEqualTo(creations.getLast().registration().streamSessionId());
    assertThat(current(started).currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Ready.class);
  }

  // A direct-play stream session lists the tracks of the extraction that it started with (ADR
  // 0112). A later extraction lost one of them, and the replacement reads the later one.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the stream session when the replacement does not serve"
          + " the chosen subtitle track")
  void shouldRefuseTheSwitchAndKeepTheStreamSessionWhenTheReplacementDoesNotServeTheChosenTrack() {
    storeExtraction(ENGLISH, FRENCH);
    nextShape = AS_DIRECT_PLAY;
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(value = WorkersReport.class, names = "WHILE_IT_STARTS", mode = Mode.EXCLUDE)
  @DisplayName(
      "Should start the next stream session on another encoder when the hardware encoder of a"
          + " replacement without the chosen track fails while the replacement ends")
  void shouldAvoidTheHardwareEncoderThatFailedWhileAReplacementWithoutTheTrackEnded(
      WorkersReport moment) {
    var started =
        refuseASwitchWhileTheWorkerFailsItsEndingReplacement(
            moment, this::failTheHardwareEncoderOf);

    reportTheFormatFailureOf(started, streamIdOf(started));

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
  }

  // ADR 0106: the replacement never played, so its failure rules out no format.
  @ParameterizedTest(name = "{0}")
  @EnumSource(value = WorkersReport.class, names = "WHILE_IT_STARTS", mode = Mode.EXCLUDE)
  @DisplayName(
      "Should start the next stream session in any format when the worker fails a replacement"
          + " without the chosen track while the replacement ends")
  void shouldRuleOutNoFormatWhenTheWorkerFailsAReplacementWithoutTheTrackWhileItEnds(
      WorkersReport moment) {
    var started =
        refuseASwitchWhileTheWorkerFailsItsEndingReplacement(
            moment,
            replacement ->
                playback.onTerminalTranscodeFailure(invalidSpecificationOf(replacement)));

    reportTheFormatFailureOf(started, streamIdOf(started));

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().excludedEncodeCodecFamilies()).isEmpty();
    assertThat(creations.getLast().excludedEncodeFormats()).isEmpty();
  }

  // ADR 0094: the track ends early in every later stream session. The replacement never played, so
  // what plays can still copy the video.
  @ParameterizedTest(name = "{0}")
  @EnumSource(value = WorkersReport.class, names = "WHILE_IT_STARTS", mode = Mode.EXCLUDE)
  @DisplayName(
      "Should still copy the video when a multiplexed audio track of a replacement without the"
          + " chosen track has no samples while the replacement ends")
  void shouldStillCopyTheVideoWhenAMultiplexedTrackOfAnEndingReplacementHasNoSamples(
      WorkersReport moment) {
    command = originalPlayback();
    var started =
        refuseASwitchWhileTheWorkerFailsItsEndingReplacement(
            moment, this::reportAMultiplexedTrackWithoutSamplesIn);

    reportTheFormatFailureOf(started, streamIdOf(started));

    assertThatTheVideoCanStillBeCopiedWithoutTheEmptyTrack();
  }

  @Test
  @DisplayName(
      "Should still copy the video when a multiplexed audio track of a replacement has no samples"
          + " while the replacement starts")
  void shouldStillCopyTheVideoWhenAMultiplexedTrackOfAStartingReplacementHasNoSamples() {
    var started = startOriginalDirectPlay();
    storeExtraction(ENGLISH);
    streams.whileNextSessionStarts(
        () -> reportAMultiplexedTrackWithoutSamplesIn(creations.getLast().registration()));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    reportTheFormatFailureOf(started, streamIdOf(started));
    assertThatTheVideoCanStillBeCopiedWithoutTheEmptyTrack();
  }

  private void reportAMultiplexedTrackWithoutSamplesIn(StreamSessionRegistration registration) {
    playback.onCopiedStreamsWithoutSamples(
        copiedAudioWithoutSamples(registration).namesCopiedVideoOrMultiplexedTrack(true).build());
  }

  private void assertThatTheVideoCanStillBeCopiedWithoutTheEmptyTrack() {
    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(creations.getLast().streamsEndingEarly()).containsExactly(ENGLISH_STREAM_INDEX);
  }

  /** When a worker reports its stream session, which another one replaces or which gives way. */
  private enum WorkersReport {
    WHILE_IT_STARTS,
    BEFORE_IT_IS_REMOVED,
    BEFORE_ITS_WORKER_STOPS
  }

  private void at(WorkersReport moment, Runnable report) {
    switch (moment) {
      case WHILE_IT_STARTS -> report.run();
      case BEFORE_IT_IS_REMOVED -> streams.beforeNextDestroy(report);
      case BEFORE_ITS_WORKER_STOPS -> streams.afterNextRemoval(report);
    }
  }

  // The replacement ends because it lacks the chosen track, and its worker can report until then.
  private PlaybackSessionSnapshot refuseASwitchWhileTheWorkerFailsItsEndingReplacement(
      WorkersReport moment, Consumer<StreamSessionRegistration> workersReport) {
    storeExtraction(ENGLISH, FRENCH);
    nextShape = AS_DIRECT_PLAY;
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    nextShape = session -> session.transcodeDecision(fullTranscodeDecision("h264"));
    at(moment, () -> workersReport.accept(creations.getLast().registration()));

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    return started;
  }

  @Test
  @DisplayName(
      "Should recover from the worker's failure with the chosen track when the replacement is"
          + " refused")
  void shouldRecoverFromTheWorkersFailureWithTheChosenTrackWhenTheReplacementIsRefused() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());

    var recovered = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(0));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
  }

  // The stored extraction lost the track, so no format attempt after the failed copy plays it.
  @Test
  @DisplayName(
      "Should refuse the switch and recover on the earlier subtitle choice when the replaced copy"
          + " fails while a replacement without the chosen track starts")
  void shouldRecoverOnTheEarlierChoiceWhenTheReplacementOfAFailedCopyLacksTheTrack() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts =
        () -> {
          storeExtraction(ENGLISH);
          failTheCopyOf(started);
        };

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(current(started)));
  }

  // A transcode slot holds one encode. The replacement of an encode encodes too, so on a worker
  // with one slot it could never start beside the stream session that it replaces.
  @Test
  @DisplayName(
      "Should end an encoding stream session before its replacement starts when the worker has"
          + " one transcode slot")
  void shouldEndAnEncodingStreamSessionBeforeItsReplacementStartsWhenTheWorkerHasOneSlot() {
    streams.limitEncodingStreamSessionsTo(1);
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));

    assertThat(streamSessionOf(switched).getSubtitles().renditions()).containsExactly(ENGLISH);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(0));
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(switched.formatAttemptCount()).isEqualTo(encoding.formatAttemptCount());
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
  }

  // The streaming service refuses a negative position, but only once the encode has ended.
  @Test
  @DisplayName(
      "Should keep an encoding stream session playing when the viewer's position is negative")
  void shouldKeepAnEncodingStreamSessionPlayingWhenTheViewersPositionIsNegative() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);

    var outcome =
        switcher.switchSubtitleTrack(
            switchCommand(encoding).position(Duration.ofSeconds(-1)).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(
            new SubtitleTrackSwitchRejection.StreamSessionRefused(
                new CreateStreamSessionRejection.StartPositionOutOfRange()));
    assertThat(streamIdOf(current(encoding))).isEqualTo(streamIdOf(encoding));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(encoding));
  }

  @ParameterizedTest
  @MethodSource("switchesThatStartNoStreamSession")
  @DisplayName("Should refuse a negative position when the switch would start no stream session")
  void shouldRefuseANegativePositionWhenTheSwitchWouldStartNoStreamSession(
      UnaryOperator<SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder>
          namingNothingToStart) {
    storeExtraction(ENGLISH);
    var started = acceptedPlayback(playback.start(command));
    var negative = switchCommand(started).position(Duration.ofSeconds(-1));

    var outcome = switcher.switchSubtitleTrack(namingNothingToStart.apply(negative).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(
            new SubtitleTrackSwitchRejection.StreamSessionRefused(
                new CreateStreamSessionRejection.StartPositionOutOfRange()));
    assertThat(creations).hasSize(1);
  }

  private static Stream<Arguments> switchesThatStartNoStreamSession() {
    return Stream.of(
        switchNaming("the track that the stream session serves", switched -> switched),
        switchNaming("no track", switched -> switched.subtitleTrackPosition(OptionalInt.empty())),
        switchNaming(
            "a track that no extraction holds",
            switched -> switched.subtitleTrackPosition(OptionalInt.of(7))),
        switchNaming(
            "a stream session that is not current",
            switched -> switched.streamSessionId(UUID.randomUUID())));
  }

  private static Arguments switchNaming(
      String named,
      UnaryOperator<SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder>
          change) {
    return Arguments.of(Named.of(named, change));
  }

  // The stored extraction lost the track after the switcher read it. The encode has ended, so
  // the new stream session plays on.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the new stream session when the replacement of an"
          + " encoding stream session does not serve the chosen subtitle track")
  void shouldRefuseTheSwitchAndKeepTheNewStreamSessionWhenTheReplacementOfAnEncodeLacksTheTrack() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);

    var outcome = switchTo(encoding, OptionalInt.of(1));

    var playing = current(encoding);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(streamIdOf(playing)).isNotEqualTo(streamIdOf(encoding));
    assertThat(streamSessionOf(playing).getSubtitles().renditions()).containsExactly(ENGLISH);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(playing));
  }

  @Test
  @DisplayName(
      "Should keep the earlier subtitle choice in later format attempts when the replacement of"
          + " an encoding stream session does not serve the chosen subtitle track")
  void shouldKeepTheEarlierSubtitleChoiceWhenTheReplacementOfAnEncodeLacksTheTrack() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    switchTo(encoding, OptionalInt.of(1));

    failTheHardwareEncoderOf(registrationOf(current(encoding)));

    assertThat(creations).hasSize(4);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  @Test
  @DisplayName(
      "Should keep the earlier subtitle choice in the recovery when the replacement of an encoding"
          + " stream session lacks the chosen track and fails before the switch answers")
  void shouldKeepTheEarlierSubtitleChoiceWhenAReplacementWithoutTheTrackFailsBeforeTheAnswer() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> failTheHardwareEncoderOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations).hasSize(4);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  @Test
  @DisplayName(
      "Should refuse the switch when its stream session lacks the chosen track and the recovery"
          + " after it still starts")
  void shouldRefuseTheSwitchWhenTheRecoveryAfterAReplacementWithoutTheTrackStillStarts() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    var queued = new ArrayDeque<Runnable>();
    laterFormatAttempts = queued::add;
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> failTheHardwareEncoderOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(queued).hasSize(1);
  }

  // A worker can store the first media segment before the creation of its stream session returns.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the earlier subtitle choice when a replacement without the"
          + " chosen track stored a media segment before it became current")
  void shouldRefuseTheSwitchWhenAReplacementWithoutTheTrackStoredASegmentBeforeItBecameCurrent() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts =
        () -> {
          storeExtraction(ENGLISH);
          storeTheFirstMediaSegmentOf(creations.getLast().registration());
        };

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    failTheHardwareEncoderOf(registrationOf(current(encoding)));
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  @Test
  @DisplayName(
      "Should refuse the switch when a replacement without the chosen track stores its first media"
          + " segment before the switch answers")
  void shouldRefuseTheSwitchWhenAReplacementWithoutTheTrackStoresASegmentBeforeTheAnswer() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> storeTheFirstMediaSegmentOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
  }

  @Test
  @DisplayName(
      "Should continue in software on the earlier subtitle choice when a replacement without the"
          + " chosen track lost its hardware encoder before it became current")
  void shouldContinueOnTheEarlierChoiceWhenAReplacementWithoutTheTrackLostItsEncoderAtItsStart() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    streams.whileNextSessionStarts(
        () -> failTheHardwareEncoderOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  // The replacement itself still has the track, so it takes the place of the copy that played on.
  @ParameterizedTest(name = "after its first media segment: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should refuse a switch from a copy when only the software continuation of the replacement"
          + " lacks the chosen track")
  void shouldRefuseASwitchFromACopyWhenOnlyTheSoftwareContinuationLacksTheTrack(
      boolean afterItsFirstMediaSegment) {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    nextShape = session -> session.transcodeDecision(fullTranscodeDecision("h264"));
    streams.whileNextSessionStarts(() -> {
      var replacement = creations.getLast().registration();
      if (afterItsFirstMediaSegment) {
        storeTheFirstMediaSegmentOf(replacement);
      }

      loseTheFrenchTrack();
      failTheHardwareEncoderOf(replacement);
    });

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations.getLast().softwareContinuation()).isPresent();
    assertThatTheNextStreamSessionKeepsTheEarlierSubtitleChoice(started);
  }

  @Test
  @DisplayName(
      "Should refuse a switch from an encode when the replacement stored its first media segment and"
          + " only its software continuation lacks the chosen track")
  void shouldRefuseASwitchFromAnEncodeWhenOnlyTheSoftwareContinuationLacksTheTrack() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          var replacement = creations.getLast().registration();
          storeTheFirstMediaSegmentOf(replacement);
          loseTheFrenchTrack();
          failTheHardwareEncoderOf(replacement);
        });

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations.getLast().softwareContinuation()).isPresent();
    assertThatTheNextStreamSessionKeepsTheEarlierSubtitleChoice(encoding);
  }

  // These failures do not return a switch to the earlier track (ADR 0094, ADR 0106).
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresThatARecoveryOnTheChosenTrackFollows")
  @DisplayName(
      "Should refuse the switch when a recovery takes the place of the replacement before the switch"
          + " answers and only the recovery lacks the chosen track")
  void shouldRefuseTheSwitchWhenOnlyTheRecoveryFromTheReplacementLacksTheTrack(
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> failing) {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          loseTheFrenchTrack();
          failing.accept(playback, creations.getLast().registration());
        });

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(current(started).formatAttemptCount()).isEqualTo(2);
    assertThatTheNextStreamSessionKeepsTheEarlierSubtitleChoice(started);
  }

  private static Stream<Arguments> failuresThatARecoveryOnTheChosenTrackFollows() {
    return Stream.of(
        jobFailure(
            "copied audio without samples",
            (service, registration) ->
                service.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(registration))),
        jobFailure(
            "copied audio without samples, after the first media segment",
            (service, registration) -> {
              service.onMediaSegmentStored(firstMediaSegmentOf(registration));
              service.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(registration));
            }),
        jobFailure(
            "a failed copy, after the first media segment",
            (service, registration) -> {
              service.onMediaSegmentStored(firstMediaSegmentOf(registration));
              service.onVideoCopyOutputMismatch(
                  new VideoCopyOutputMismatchEvent(registration, UUID.randomUUID(), "default"));
            }));
  }

  private static CopiedStreamsWithoutSamplesEvent copiedAudioWithoutSamplesIn(
      StreamSessionRegistration registration) {
    return copiedAudioWithoutSamples(registration)
        .namesCopiedVideoOrMultiplexedTrack(false)
        .build();
  }

  private static CopiedStreamsWithoutSamplesEvent.CopiedStreamsWithoutSamplesEventBuilder
      copiedAudioWithoutSamples(StreamSessionRegistration registration) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .streamIndexes(Set.of(ENGLISH_STREAM_INDEX));
  }

  // The extraction changes, so the next stream session serves no French subtitles.
  private void loseTheFrenchTrack() {
    storeExtraction(ENGLISH);
    nextShape = SubtitleTrackSwitchTest::servingOnlyEnglish;
  }

  // A switch to another audio track starts a stream session with the subtitle choice as it is.
  private void assertThatTheNextStreamSessionKeepsTheEarlierSubtitleChoice(
      PlaybackSessionSnapshot started) {
    accepted(playback.switchAudioTrack(audioSwitchTo(current(started), FRENCH_AUDIO)));

    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
  }

  @Test
  @DisplayName(
      "Should refuse the switch as closed when the playback session ends after a replacement"
          + " without the chosen track became current and before the switch answers")
  void shouldRefuseTheSwitchAsClosedWhenPlaybackEndsAfterAReplacementWithoutTheTrackStarted() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> playback.close(playbackRequest(encoding, command)));

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
  }

  // The viewer read that the switch succeeded, and no message tells them that it no longer does.
  @Test
  @DisplayName(
      "Should keep the chosen subtitle track for later stream sessions when the replacement's"
          + " software continuation lacks it after the switch succeeded")
  void shouldKeepTheChosenTrackWhenTheSoftwareContinuationLacksItAfterTheSwitchSucceeded() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(1)));
    storeExtraction(ENGLISH);
    nextShape = SubtitleTrackSwitchTest::servingOnlyEnglish;
    failTheHardwareEncoderOf(registrationOf(switched));

    accepted(playback.switchAudioTrack(audioSwitchTo(current(encoding), FRENCH_AUDIO)));

    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(1));
  }

  // The viewer turns subtitles off once the new stream session is current, before the switch finds
  // that it lacks the chosen track.
  @Test
  @DisplayName(
      "Should keep subtitles off when the viewer turns them off as the replacement of an encoding"
          + " stream session that lacks the chosen track becomes current")
  void shouldKeepSubtitlesOffWhenTurnedOffAsAnEncodesReplacementWithoutTheTrackBecomesCurrent() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = () -> storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() ->
            accepted(
                switcher.switchSubtitleTrack(
                    switchCommand(encoding)
                        .streamSessionId(creations.getLast().registration().streamSessionId())
                        .subtitleTrackPosition(OptionalInt.empty())
                        .build())));
    var outcome = switchTo(encoding, OptionalInt.of(1));

    failTheHardwareEncoderOf(registrationOf(current(encoding)));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations).hasSize(4);
    assertThat(creations.getLast().subtitleTrackChoice()).isEqualTo(new SubtitleTrackChoice.Off());
  }

  // The encode ended to make room, so nothing plays once its replacement is refused. A stream
  // session on the earlier subtitle choice starts in its place.
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again at the viewer's position when the"
          + " replacement of an encoding stream session is refused")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheReplacementOfAnEncodeIsRefused() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(noCapacity);

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var restarted = current(encoding);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionRefused(noCapacity));
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(restarted.formatAttemptCount()).isEqualTo(encoding.formatAttemptCount());
    assertThat(restarted.trackSwitchFailure()).isEmpty();
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(restarted));
  }

  // Nothing plays once the earlier choice is refused too, so the refusal would tell the client
  // that the earlier choice plays on.
  @Test
  @DisplayName(
      "Should end playback and refuse the switch with that failure when the earlier subtitle"
          + " choice cannot start again after the replacement was refused")
  void shouldEndPlaybackAndRefuseTheSwitchWithThatFailureWhenTheEarlierChoiceIsRefusedToo() {
    var encoding = startEncodingAfterAFailedCopy();
    laterFormatAttempts = new ArrayDeque<Runnable>()::add;
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(noCapacity);
    whileTheNextStreamSessionStarts = () -> streams.rejectNextCreation(noCapacity);

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.CreationRejected(noCapacity);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ended));
    assertThat(liveStreamSessions()).isEmpty();
  }

  // The stream session serves English, and no replacement would gain the track that the viewer
  // names.
  @Test
  @DisplayName(
      "Should refuse a subtitle track that neither the stream session nor a replacement serves")
  void shouldRefuseASubtitleTrackThatNeitherTheStreamSessionNorAReplacementServes() {
    storeExtraction(ENGLISH);
    var started = acceptedPlayback(playback.start(command));

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(creations).hasSize(1);
  }

  // Original's direct play failed before the switch, so the replacement may copy but not play
  // directly.
  @Test
  @DisplayName(
      "Should keep copying without direct play when the replaced stream session copied after"
          + " direct play failed")
  void shouldKeepCopyingWithoutDirectPlayWhenTheReplacedStreamSessionCopiedAfterDirectPlayFailed() {
    var started = startOriginalDirectPlay();
    reportTheFormatFailureOf(started, streamIdOf(started));
    var copying = current(started);
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(copying, OptionalInt.of(0)));

    assertThat(creations.get(1).videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(switched.formatAttemptCount()).isEqualTo(copying.formatAttemptCount());
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
  }

  // The worker reports the replacement's failure before its creation returns.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the stream session when the worker fails the"
          + " replacement while it starts")
  void shouldRefuseTheSwitchAndKeepTheStreamSessionWhenTheWorkerFailsTheReplacementAsItStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () ->
            playback.onTerminalTranscodeFailure(
                invalidSpecificationOf(creations.getLast().registration()));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(current(started).trackSwitchFailure()).isEmpty();
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  // The extraction lost the track too. The failure explains more than that, so it is the answer.
  @Test
  @DisplayName(
      "Should refuse the switch as failed when the worker fails a replacement that lacks the"
          + " chosen track")
  void shouldRefuseTheSwitchAsFailedWhenTheWorkerFailsAReplacementThatLacksTheChosenTrack() {
    storeExtraction(ENGLISH, FRENCH);
    nextShape = AS_DIRECT_PLAY;
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = this::failTheStreamSessionThatStarts;

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
  }

  @Test
  @DisplayName(
      "Should refuse the switch as failed when the worker fails a replacement whose audio ended")
  void shouldRefuseTheSwitchAsFailedWhenTheWorkerFailsAReplacementWhoseAudioEnded() {
    nextShape = SubtitleTrackSwitchTest::servingOnlyEnglish;
    var started = acceptedPlayback(playback.start(command));
    whileTheNextStreamSessionStarts = this::failTheStreamSessionThatStarts;
    nextShape =
        session ->
            session
                .mediaProbe(ENGLISH_AND_FRENCH)
                .fixedMediaEnd(Optional.of(VIEWER_POSITION))
                .startPosition(VIEWER_POSITION);

    var outcome = playback.switchAudioTrack(audioSwitchTo(started, FRENCH_AUDIO));

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.StreamSessionFailed());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
  }

  // Direct play sends the whole file and chooses no end, so where the source ends refuses nothing.
  @Test
  @DisplayName(
      "Should start the chosen audio track when the viewer leaves direct play at the source's end")
  void shouldStartTheChosenAudioTrackWhenTheViewerLeavesDirectPlayAtTheSourcesEnd() {
    var ended = ENGLISH_AND_FRENCH.toBuilder().duration(VIEWER_POSITION).build();
    nextShape = session -> AS_DIRECT_PLAY.apply(session).mediaProbe(ended);
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(playback.switchAudioTrack(audioSwitchTo(started, FRENCH_AUDIO)));

    assertThat(streamIdOf(switched))
        .isEqualTo(creations.getLast().registration().streamSessionId())
        .isNotEqualTo(streamIdOf(started));
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH_AUDIO);
  }

  // The transcode worker went away after admission chose it and before the job reached it.
  @Test
  @DisplayName(
      "Should refuse the switch and keep the stream session when the replacement's transcode"
          + " cannot start")
  void shouldRefuseTheSwitchAndKeepTheStreamSessionWhenTheReplacementsTranscodeCannotStart() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = SubtitleTrackSwitchTest::noWorkerRunsTheStreamSession;

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(streamIdOf(current(started))).isEqualTo(streamIdOf(started));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  @Test
  @DisplayName(
      "Should refuse the switch as closed when the playback session ends while the replacement"
          + " starts")
  void shouldRefuseTheSwitchAsClosedWhenThePlaybackSessionEndsWhileTheReplacementStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> playback.close(playbackRequest(started, command));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(liveStreamSessions()).isEmpty();
  }

  // The switcher reads the playback session, then the stored extraction, and only then switches.
  @Test
  @DisplayName(
      "Should refuse the switch as closed when the playback session ends while its stored"
          + " extraction is read")
  void shouldRefuseTheSwitchAsClosedWhenThePlaybackSessionEndsWhileItsStoredExtractionIsRead() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheStoredExtractionIsRead = () -> playback.close(playbackRequest(started, command));

    var outcome = switchTo(started, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(creations).hasSize(1);
    assertThat(liveStreamSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no replacement when another format attempt becomes current while the stored"
          + " extraction is read")
  void shouldStartNoReplacementWhenAnotherFormatAttemptBecomesCurrentWhileTheExtractionIsRead() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheStoredExtractionIsRead = () -> failTheCopyOf(started);

    var refused = rejectionOf(switchTo(started, OptionalInt.of(0)));

    var recovery = playback.access(playbackRequest(started, command)).orElseThrow();
    assertThat(refused).isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionReplaced(recovery));
    assertThat(streamIdOf(recovery)).isNotEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(2);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovery));
  }

  // The client read the id of a format attempt whose stream session is not ready yet.
  @Test
  @DisplayName(
      "Should start no replacement when the client names a format attempt that still starts")
  void shouldStartNoReplacementWhenTheClientNamesAFormatAttemptThatStillStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var duringTheStart = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts =
        () ->
            duringTheStart.set(
                accepted(switcher.switchSubtitleTrack(namingTheLastCreation(started))));

    failTheCopyOf(started);

    assertThat(duringTheStart.get().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(creations).hasSize(2);
  }

  // The playback session guards its own lock, whatever its caller checked before.
  @Test
  @DisplayName(
      "Should start no replacement when the playback session is asked to replace a format attempt"
          + " that still starts")
  void shouldStartNoReplacementWhenThePlaybackSessionIsAskedToReplaceAFormatAttemptThatStarts() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var duringTheStart = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts =
        () ->
            duringTheStart.set(
                accepted(playback.switchSubtitleTrack(namingTheLastCreation(started))));

    failTheCopyOf(started);

    assertThat(duringTheStart.get().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(creations).hasSize(2);
  }

  // Nothing plays once the encode has ended, so a stream session on the earlier subtitle choice
  // takes the place of the replacement that the worker fails (ADR 0106).
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again at the viewer's position when the worker"
          + " fails the replacement of an encoding stream session while it starts")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheWorkerFailsTheReplacementOfAnEncode() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () ->
            playback.onTerminalTranscodeFailure(
                invalidSpecificationOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // The server starts the stream session on the earlier choice on another thread, so the switch
  // answers while that stream session starts.
  @Test
  @DisplayName(
      "Should name the failed subtitle switch while the stream session on the earlier subtitle"
          + " choice starts")
  void shouldNameTheFailedSubtitleSwitchWhileTheStreamSessionOnTheEarlierChoiceStarts() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    laterFormatAttempts = new ArrayDeque<Runnable>()::add;
    whileTheNextStreamSessionStarts =
        () ->
            playback.onTerminalTranscodeFailure(
                invalidSpecificationOf(creations.getLast().registration()));

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var starting = current(encoding);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(starting.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(starting.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
  }

  // The transcode worker went away after admission chose it and before the job reached it.
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again at the viewer's position when the transcode"
          + " of the replacement of an encoding stream session cannot start")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheReplacementOfAnEncodeCannotStart() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = SubtitleTrackSwitchTest::noWorkerRunsTheStreamSession;

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  @Test
  @DisplayName(
      "Should end playback with the earlier subtitle choice's failure when the replacement of an"
          + " encoding stream session fails and the earlier choice cannot start either")
  void shouldEndPlaybackWithTheEarlierChoicesFailureWhenItCannotStartAfterTheReplacementFails() {
    var encoding = startEncodingAfterAFailedCopy();
    laterFormatAttempts = new ArrayDeque<Runnable>()::add;
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    whileTheNextStreamSessionStarts =
        () -> {
          streams.rejectNextCreation(noCapacity);
          noWorkerRunsTheStreamSession();
        };

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.CreationRejected(noCapacity);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ended));
    assertThat(current(encoding).trackSwitchFailure()).isEmpty();
    assertThat(liveStreamSessions()).isEmpty();
  }

  // A replacement counts as starting until it stores its first media segment, so every job
  // failure before then returns to the earlier subtitle choice (ADR 0106).
  @ParameterizedTest
  @MethodSource("jobFailures")
  @DisplayName(
      "Should start the earlier subtitle choice again at the viewer's position when the"
          + " replacement fails before it stores its first media segment")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheReplacementFailsBeforeItsFirstSegment(
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> failing) {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));

    failing.accept(playback, registrationOf(switched));

    assertThat(streamIdOf(current(started))).isNotEqualTo(streamIdOf(switched));
    assertThatTheEarlierSubtitleChoicePlaysAgain(started);
  }

  private static Stream<Arguments> jobFailures() {
    var terminalFailures =
        Stream.of(TranscodeFailure.values())
            .map(failure ->
                jobFailure(
                    failure.name(),
                    (service, registration) ->
                        service.onTerminalTranscodeFailure(
                            TerminalTranscodeFailureEvent.builder()
                                .registration(registration)
                                .jobAttemptId(UUID.randomUUID())
                                .variantLabel("default")
                                .failure(failure)
                                .build())));
    var copyFailures =
        Stream.of(
            jobFailure(
                "a copy that the worker could not make",
                (service, registration) ->
                    service.onVideoCopyOutputMismatch(
                        new VideoCopyOutputMismatchEvent(
                            registration, UUID.randomUUID(), "default"))),
            jobFailure(
                "a copy that ran short",
                (service, registration) ->
                    service.onCopiedVariantRanShort(
                        new CopiedVariantRanShortEvent(
                            registration, UUID.randomUUID(), "default"))),
            jobFailure(
                "a Dolby Vision conversion that failed",
                (service, registration) ->
                    service.onDolbyVisionConversionFailed(
                        new DolbyVisionConversionFailedEvent(
                            registration, UUID.randomUUID(), "default"))));
    return Stream.concat(terminalFailures, copyFailures);
  }

  private static Arguments jobFailure(
      String named, BiConsumer<PlaybackSessionService, StreamSessionRegistration> failing) {
    return Arguments.of(Named.of(named, failing));
  }

  // The player reported its timeline in the replacement, which lets an ordinary format attempt
  // start at the beginning. The return starts where the viewer switched.
  @Test
  @DisplayName(
      "Should return to the viewer's position when the replacement fails after the player reported"
          + " its timeline")
  void shouldReturnToTheViewersPositionWhenTheReplacementFailsAfterThePlayerReportedItsTimeline() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));
    streamSessionOf(switched).updatePlaybackState(90, PlaybackState.PLAYING);

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(switched)));

    assertThatTheEarlierSubtitleChoicePlaysAgain(started);
  }

  // The worker retries a job that FFmpeg fails, so a failure that it gives up on reaches the
  // playback session as the client's report once the client's segment request ends (ADR 0052).
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again when the client reports that the"
          + " replacement failed before its first media segment")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheClientReportsTheReplacementFailed() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));

    var reported = reportTheFormatFailureOf(switched, streamIdOf(switched)).orElseThrow();

    assertThat(streamIdOf(reported)).isNotEqualTo(streamIdOf(switched));
    assertThat(reported.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThatTheEarlierSubtitleChoicePlaysAgain(started);
  }

  // The encode ended to make room, so the replacement is the format attempt that still starts
  // when the client's report of it arrives.
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again when the client reports that the replacement"
          + " of an encoding stream session failed while it starts")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheClientReportsTheStartingReplacementFailed() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () ->
            reportTheFormatFailureOf(
                encoding, creations.getLast().registration().streamSessionId());

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // The client's report returns to the earlier choice, which ends the replacement first. The worker
  // can report the hardware encoder until its job attempt stops.
  @ParameterizedTest(name = "{0}")
  @EnumSource(WorkersReport.class)
  @DisplayName(
      "Should start the earlier subtitle choice on another encoder when the replacement's hardware"
          + " encoder fails after the client reported that the replacement failed while it starts")
  void shouldStartTheEarlierChoiceOnAnotherEncoderWhenTheEncoderFailsAfterTheClientsReport(
      WorkersReport moment) {
    var encoding = startEncodingAfterAFailedCopy();

    switchWhileTheClientAndThenTheWorkerFailTheReplacement(
        encoding, moment, this::failTheHardwareEncoderOf);

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
  }

  // ADR 0106: the replacement never played, so its failure rules out no format.
  @ParameterizedTest(name = "{0}")
  @EnumSource(WorkersReport.class)
  @DisplayName(
      "Should start the earlier subtitle choice in the same format when the worker fails the"
          + " replacement after the client reported that it failed while it starts")
  void shouldStartTheEarlierChoiceInTheSameFormatWhenTheWorkerFailsItAfterTheClientsReport(
      WorkersReport moment) {
    var encoding = startEncodingAfterAFailedCopy();

    switchWhileTheClientAndThenTheWorkerFailTheReplacement(
        encoding,
        moment,
        replacement -> playback.onTerminalTranscodeFailure(invalidSpecificationOf(replacement)));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().excludedEncodeCodecFamilies()).isEmpty();
    assertThat(creations.getLast().excludedEncodeFormats()).isEmpty();
  }

  // ADR 0094: the track ends early in every later stream session.
  @ParameterizedTest(name = "{0}")
  @EnumSource(WorkersReport.class)
  @DisplayName(
      "Should end the audio track early in the earlier subtitle choice when the worker finds no"
          + " samples of it after the client reported that the replacement failed while it starts")
  void shouldEndTheTrackEarlyWhenTheWorkerFindsNoSamplesOfItAfterTheClientsReport(
      WorkersReport moment) {
    var encoding = startEncodingAfterAFailedCopy();

    switchWhileTheClientAndThenTheWorkerFailTheReplacement(
        encoding,
        moment,
        replacement ->
            playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(replacement)));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().streamsEndingEarly()).containsExactly(ENGLISH_STREAM_INDEX);
  }

  // The announcement names the replacement while the encode that it replaces still ends.
  @Test
  @DisplayName(
      "Should start only the earlier subtitle choice when the client reports the replacement"
          + " failed before it starts")
  void shouldStartOnlyTheEarlierSubtitleChoiceWhenTheReplacementFailsBeforeItStarts() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var startedBefore = creations.size();
    streams.beforeNextDestroy(
        () -> reportTheFormatFailureOf(encoding, streamIdOf(current(encoding))));

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThat(creations).hasSize(startedBefore + 1);
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // The replaced stream session ends after the replacement became current and before the switch
  // answers, so a failure of the replacement then still falls inside the call.
  @Test
  @DisplayName(
      "Should refuse the switch and start the earlier subtitle choice again when the replacement"
          + " fails while the replaced stream session ends")
  void shouldRefuseTheSwitchWhenTheReplacementFailsWhileTheReplacedStreamSessionEnds() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    whileTheNextStreamSessionStarts = failTheReplacementWhileTheReplacedStreamSessionEnds();

    var outcome = switchTo(started, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(started);
  }

  @Test
  @DisplayName(
      "Should end playback with the earlier subtitle choice's failure when the replacement fails"
          + " while the replaced stream session ends and the earlier choice cannot start")
  void shouldEndPlaybackWhenTheReplacementFailsWhileTheReplacedEndsAndTheEarlierCannotStart() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    var failing = failTheReplacementWhileTheReplacedStreamSessionEnds();
    whileTheNextStreamSessionStarts =
        () -> {
          failing.run();
          streams.rejectNextCreation(noCapacity);
        };

    var outcome = switchTo(started, OptionalInt.of(1));

    var ended = new PlaybackSessionFailure.CreationRejected(noCapacity);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThat(current(started).trackSwitchFailure()).isEmpty();
    assertThat(liveStreamSessions()).isEmpty();
  }

  // Creating a stream session returns once its job reaches a worker, so FFmpeg's failure of that
  // job arrives after the switch answered.
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again when the replacement of an encoding stream"
          + " session fails after the switch answered and before its first media segment")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheReplacementOfAnEncodeFailsAfterTheAnswer() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(switched)));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // ADR 0044: the replacement continues on the software encoder with the chosen track.
  @Test
  @DisplayName(
      "Should continue the replacement on the software encoder when its hardware encoder fails"
          + " before its first media segment")
  void shouldContinueTheReplacementInSoftwareWhenItsHardwareEncoderFailsBeforeItsFirstSegment() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));

    failTheHardwareEncoderOf(registrationOf(switched));

    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.AtPosition(0));
    assertThat(current(encoding).trackSwitchFailure()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again in software when the replacement's software"
          + " continuation fails before its first media segment")
  void
      shouldStartTheEarlierSubtitleChoiceAgainWhenTheSoftwareContinuationFailsBeforeItsFirstSegment() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(current(encoding))));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
  }

  @Test
  @DisplayName(
      "Should refuse the switch as failed and start the earlier subtitle choice again when the"
          + " replacement's software continuation fails before the switch answers")
  void shouldRefuseTheSwitchAsFailedWhenTheSoftwareContinuationFailsBeforeTheSwitchAnswers() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          playback.onRequestedVariantHardwareEncoderFailed(
              new RequestedVariantHardwareEncoderFailedEvent(
                  creations.getLast().registration(), "default"));
          playback.onTerminalTranscodeFailure(
              invalidSpecificationOf(creations.getLast().registration()));
        });

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // The continuation starts on another thread, so the client's report can name it before then.
  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again when the client reports that the"
          + " replacement's software continuation failed while it starts")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheClientReportsTheStartingContinuationFailed() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    var notYetStarted = new ArrayDeque<Runnable>();
    laterFormatAttempts = notYetStarted::add;
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    playback.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(encoding.playbackSessionId())
            .streamSessionId(streamIdOf(current(encoding)))
            .identity(command.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
    notYetStarted.forEach(Runnable::run);

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again in software when the worker refuses the"
          + " replacement's software continuation")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenTheWorkerRefusesTheSoftwareContinuation() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());

    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
  }

  @Test
  @DisplayName(
      "Should start the earlier subtitle choice again when no worker runs the replacement's"
          + " software continuation")
  void shouldStartTheEarlierSubtitleChoiceAgainWhenNoWorkerRunsTheSoftwareContinuation() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    whileTheNextStreamSessionStarts = SubtitleTrackSwitchTest::noWorkerRunsTheStreamSession;

    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  @Test
  @DisplayName(
      "Should refuse the switch as failed when no worker runs the replacement's software"
          + " continuation before the switch answers")
  void shouldRefuseTheSwitchAsFailedWhenNoWorkerRunsTheSoftwareContinuationBeforeTheAnswer() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          whileTheNextStreamSessionStarts = SubtitleTrackSwitchTest::noWorkerRunsTheStreamSession;
          playback.onRequestedVariantHardwareEncoderFailed(
              new RequestedVariantHardwareEncoderFailedEvent(
                  creations.getLast().registration(), "default"));
        });

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // A worker can store the continuation's first media segment and disconnect before the
  // continuation's creation returns, so the first segment closes the switch before that failure.
  @Test
  @DisplayName(
      "Should end playback as a failed start when the replacement's software continuation stores"
          + " its first media segment before no worker runs it")
  void
      shouldEndPlaybackAsAFailedStartWhenTheContinuationStoresItsFirstSegmentBeforeNoWorkerRunsIt() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    whileTheNextStreamSessionStarts =
        () -> {
          storeTheFirstMediaSegmentOf(current(encoding));
          noWorkerRunsTheStreamSession();
        };

    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    assertThatPlaybackEndedWith(encoding, new PlaybackSessionFailure.StartupFailed());
    assertThat(liveStreamSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end playback as a failed start when the creation of the replacement's software"
          + " continuation throws another failure than a transcode that no worker runs")
  void shouldEndPlaybackAsAFailedStartWhenTheSoftwareContinuationsCreationThrows() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    whileTheNextStreamSessionStarts =
        () -> {
          throw new IllegalStateException("The worker connection dropped");
        };

    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    assertThatPlaybackEndedWith(encoding, new PlaybackSessionFailure.StartupFailed());
    assertThat(liveStreamSessions()).isEmpty();
  }

  // The return to the earlier choice is refused too, so the call carries playback's failure.
  @Test
  @DisplayName(
      "Should refuse the switch with playback's failure when no worker runs the replacement's"
          + " software continuation and the worker refuses the return before the switch answers")
  void
      shouldRefuseTheSwitchWithPlaybacksFailureWhenTheContinuationAndItsReturnFailBeforeTheAnswer() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          whileTheNextStreamSessionStarts =
              () -> {
                streams.rejectNextCreation(noCapacity);
                noWorkerRunsTheStreamSession();
              };
          playback.onRequestedVariantHardwareEncoderFailed(
              new RequestedVariantHardwareEncoderFailedEvent(
                  creations.getLast().registration(), "default"));
        });

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.CreationRejected(noCapacity);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThatPlaybackEndedWith(encoding, ended);
    assertThat(liveStreamSessions()).isEmpty();
  }

  // The client's report returned the earlier choice while the continuation started (ADR 0052), so
  // the continuation's refusal changes nothing.
  @Test
  @DisplayName(
      "Should play the earlier subtitle choice when the client reports that the replacement's"
          + " software continuation failed before the worker refuses it")
  void
      shouldPlayTheEarlierSubtitleChoiceWhenTheClientReportsTheContinuationFailedBeforeItsRefusal() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    whileTheNextStreamSessionStarts =
        () ->
            reportTheFormatFailureOf(
                creations.getLast().registration().streamSessionId(), encoding);

    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));

    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
  }

  // The client's report returned the earlier choice while the replacement started (ADR 0052), so
  // the replacement's failed start changes nothing.
  @Test
  @DisplayName(
      "Should refuse the switch as failed when the client reports that the replacement of an"
          + " encoding stream session failed before no worker runs it")
  void shouldRefuseTheSwitchAsFailedWhenTheClientReportsTheReplacementFailedBeforeNoWorkerRunsIt() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () -> {
          reportTheFormatFailureOf(creations.getLast().registration().streamSessionId(), encoding);
          noWorkerRunsTheStreamSession();
        };

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionFailed());
    assertThatTheEarlierSubtitleChoicePlaysAgain(encoding);
  }

  // The stored extraction loses the chosen track before the continuation starts, so the
  // continuation plays on with the earlier choice, as the switch's first stream session would.
  @Test
  @DisplayName(
      "Should refuse a subtitle track that the replacement's software continuation does not serve"
          + " when the continuation becomes current before the switch answers")
  void shouldRefuseASubtitleTrackWhenTheSoftwareContinuationLacksItBeforeTheSwitchAnswers() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH, FRENCH);
    onceTheLastStreamSessionIsReady =
        Optional.of(() -> {
          storeExtraction(ENGLISH);
          playback.onRequestedVariantHardwareEncoderFailed(
              new RequestedVariantHardwareEncoderFailedEvent(
                  creations.getLast().registration(), "default"));
        });

    var outcome = switchTo(encoding, OptionalInt.of(1));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(current(encoding).trackSwitchFailure()).isEmpty();
    assertThat(creations.getLast().softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("h264");
  }

  // The chosen track played once the continuation stored a media segment, so its failure is an
  // ordinary failure of the format attempt (ADR 0106).
  @Test
  @DisplayName(
      "Should end playback without a track switch failure when the replacement's software"
          + " continuation fails after its first media segment")
  void shouldEndPlaybackWhenTheSoftwareContinuationFailsAfterItsFirstMediaSegment() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(encoding, OptionalInt.of(0)));
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registrationOf(switched), "default"));
    var continued = current(encoding);
    storeTheFirstMediaSegmentOf(continued);

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(continued)));

    assertThatPlaybackEndedWith(encoding, new PlaybackSessionFailure.InvalidSpecification());
  }

  @Test
  @DisplayName(
      "Should keep subtitles off when the viewer turned them off before the replacement failed")
  void shouldKeepSubtitlesOffWhenTheViewerTurnedThemOffBeforeTheReplacementFailed() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));
    accepted(
        switcher.switchSubtitleTrack(
            switchCommand(switched).subtitleTrackPosition(OptionalInt.empty()).build()));

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(switched)));

    assertThat(creations.getLast().subtitleTrackChoice()).isEqualTo(new SubtitleTrackChoice.Off());
    assertThat(current(started).trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
  }

  @Test
  @DisplayName(
      "Should play the earlier subtitle choice and name the subtitle switch in the format attempt"
          + " after the stream session on the earlier choice")
  void shouldPlayTheEarlierSubtitleChoiceAndNameTheSwitchInTheFormatAttemptAfterIt() {
    var restarted = failTheSwitchToFrenchAfterItAnswered();

    failTheCopyOf(restarted);

    var recovered = current(restarted);
    assertThat(streamIdOf(recovered)).isNotEqualTo(streamIdOf(restarted));
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
  }

  // The stream session on the earlier choice is no switch's, so its own failure is ordinary.
  @Test
  @DisplayName(
      "Should end playback when the stream session on the earlier subtitle choice fails as well")
  void shouldEndPlaybackWhenTheStreamSessionOnTheEarlierSubtitleChoiceFailsAsWell() {
    var restarted = failTheSwitchToFrenchAfterItAnswered();

    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(restarted)));

    var ended = current(restarted);
    assertThat(ended.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.InvalidSpecification()));
    assertThat(ended.trackSwitchFailure()).isEmpty();
    assertThat(liveStreamSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end playback and refuse the switch with that failure when the replacement of an"
          + " encoding stream session throws while it starts")
  void
      shouldEndPlaybackAndRefuseTheSwitchWithThatFailureWhenTheReplacementOfAnEncodeThrowsWhileItStarts() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts =
        () -> {
          throw new IllegalStateException("The worker connection dropped");
        };

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var ended = new PlaybackSessionFailure.StartupFailed();
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ended));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ended));
    assertThat(liveStreamSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no stream session on the earlier subtitle choice when the playback session"
          + " ends while the refused replacement starts")
  void shouldStartNoStreamSessionOnTheEarlierChoiceWhenThePlaybackSessionEndsMeanwhile() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(noCapacity);
    whileTheNextStreamSessionStarts = () -> playback.close(playbackRequest(encoding, command));

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionRefused(noCapacity));
    assertThat(creations).hasSize(3);
    assertThat(playback.access(playbackRequest(encoding, command))).isEmpty();
    assertThat(liveStreamSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the switch as closed when another caller names the playback session")
  void shouldRefuseTheSwitchAsClosedWhenAnotherCallerNamesThePlaybackSession() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var otherCaller =
        identityFor(defaultPlaybackAuthorityBuilder().profileId(UUID.randomUUID()).build());

    var outcome =
        switcher.switchSubtitleTrack(switchCommand(started).identity(otherCaller).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(creations).hasSize(1);
  }

  // The copy fails, and the format attempt after it encodes.
  private PlaybackSessionSnapshot startEncodingAfterAFailedCopy() {
    var started = acceptedPlayback(playback.start(command));
    failTheCopyOf(started);
    return current(started);
  }

  private static StartPlaybackSessionCommand originalPlayback() {
    return startPlaybackBuilder()
        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
        .build();
  }

  private PlaybackSessionSnapshot startOriginalDirectPlay() {
    command = originalPlayback();
    nextShape = AS_DIRECT_PLAY;
    return acceptedPlayback(playback.start(command));
  }

  // The viewer switches to French, and the worker fails the new stream session after the switch
  // answered and before that stream session stored its first media segment.
  private PlaybackSessionSnapshot failTheSwitchToFrenchAfterItAnswered() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH, FRENCH);
    var switched = accepted(switchTo(started, OptionalInt.of(1)));
    playback.onTerminalTranscodeFailure(invalidSpecificationOf(registrationOf(switched)));
    return current(started);
  }

  private void failTheStreamSessionThatStarts() {
    playback.onTerminalTranscodeFailure(invalidSpecificationOf(creations.getLast().registration()));
  }

  // The earlier choice starts only once the switch answered.
  private void switchWhileTheClientAndThenTheWorkerFailTheReplacement(
      PlaybackSessionSnapshot encoding,
      WorkersReport moment,
      Consumer<StreamSessionRegistration> workersReport) {
    storeExtraction(ENGLISH);
    var queued = new ArrayDeque<Runnable>();
    laterFormatAttempts = queued::add;
    streams.whileNextSessionStarts(() -> {
      var replacement = creations.getLast().registration();
      reportTheFormatFailureOf(encoding, replacement.streamSessionId());
      at(moment, () -> workersReport.accept(replacement));
    });

    switchTo(encoding, OptionalInt.of(0));

    queued.forEach(Runnable::run);
  }

  private Runnable failTheReplacementWhileTheReplacedStreamSessionEnds() {
    return () -> {
      var replacement = creations.getLast().registration();
      streams.beforeNextDestroy(
          () -> playback.onTerminalTranscodeFailure(invalidSpecificationOf(replacement)));
    };
  }

  @Test
  @DisplayName(
      "Should let the stream session for the chosen audio track choose its own end when a subtitle"
          + " switch replaces a finished resume")
  void shouldLetTheChosenAudioChooseItsOwnEndWhenASubtitleSwitchReplacesAFinishedResume() {
    var resumedAt = ENGLISH_END.plusSeconds(7);
    command = startPlaybackBuilder().startPosition(Optional.of(resumedAt)).build();
    nextShape =
        session ->
            session
                .mediaProbe(ENGLISH_AND_FRENCH)
                .transcodeDecision(servingEveryTrackAsARendition(session))
                .fixedMediaEnd(Optional.of(ENGLISH_END))
                .startPosition(resumedAt);
    var resumed = acceptedPlayback(playback.start(command));
    assertThat(streamSessionOf(resumed).isFinishedResume()).isTrue();
    assertThat(streamSessionOf(resumed).getTranscodeDecision().audioRenditionStreamIndexes())
        .containsExactly(ENGLISH_STREAM_INDEX, FRENCH_STREAM_INDEX);
    var french = accepted(playback.switchAudioTrack(audioSwitchTo(resumed, FRENCH_AUDIO)));
    assertThat(streamIdOf(french)).isEqualTo(streamIdOf(resumed));
    storeExtraction(ENGLISH);

    accepted(switchTo(french, OptionalInt.of(0)));

    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(creations.getLast().fixedMediaEnd()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(PlaybackDelivery.class)
  @DisplayName("Should allow a finished resume when a switch leaves HLS audio alone")
  void shouldAllowAFinishedResumeWhenASwitchLeavesHlsAudioAlone(PlaybackDelivery delivery) {
    if (delivery == PlaybackDelivery.DIRECT_PLAY) {
      nextShape = session -> AS_DIRECT_PLAY.apply(session).mediaProbe(ENGLISH_AND_FRENCH);
    }

    var playing =
        delivery == PlaybackDelivery.ENCODE
            ? startEncodingAfterAFailedCopy()
            : acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    nextShape =
        session ->
            session.fixedMediaEnd(Optional.of(VIEWER_POSITION)).startPosition(VIEWER_POSITION);

    var switched =
        switch (delivery) {
          case DIRECT_PLAY ->
              accepted(playback.switchAudioTrack(audioSwitchTo(playing, FRENCH_AUDIO)));
          case ENCODE, COPY -> accepted(switchTo(playing, OptionalInt.of(0)));
        };

    assertThat(streamSessionOf(switched).isFinishedResume()).isTrue();
    assertThat(switched.formatAttemptCount()).isEqualTo(playing.formatAttemptCount());
  }

  private void reportTheFormatFailureOf(UUID streamSessionId, PlaybackSessionSnapshot snapshot) {
    playback.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(snapshot.playbackSessionId())
            .streamSessionId(streamSessionId)
            .identity(command.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
  }

  private void assertThatPlaybackEndedWith(
      PlaybackSessionSnapshot before, PlaybackSessionFailure reason) {
    var ended = current(before);
    assertThat(ended.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(reason));
    assertThat(ended.trackSwitchFailure()).isEmpty();
  }

  private static void noWorkerRunsTheStreamSession() {
    throw new TranscodeException("No connected transcode worker can run this variant");
  }

  private void assertThatTheEarlierSubtitleChoicePlaysAgain(PlaybackSessionSnapshot before) {
    var restarted = current(before);
    assertThat(restarted.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(creations.getLast().subtitleTrackChoice())
        .isEqualTo(new SubtitleTrackChoice.LanguagePreferences());
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(restarted.formatAttemptCount()).isEqualTo(before.formatAttemptCount());
    assertThat(restarted.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(restarted));
  }

  private void assertThatTheReplacementPlaysEnglish(PlaybackSessionSnapshot switched) {
    var replacement = streamSessionOf(switched);
    assertThat(replacement.getSessionId())
        .isEqualTo(creations.getLast().registration().streamSessionId());
    assertThat(replacement.servesSubtitleTrackAt(0)).isTrue();
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(liveStreamSessions()).containsExactly(replacement.getSessionId());
  }

  private Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchTo(
      PlaybackSessionSnapshot snapshot, OptionalInt subtitleTrackPosition) {
    return switcher.switchSubtitleTrack(
        switchCommand(snapshot).subtitleTrackPosition(subtitleTrackPosition).build());
  }

  private SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder
      switchCommand(PlaybackSessionSnapshot snapshot) {
    return SwitchPlaybackSubtitleTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(streamIdOf(snapshot))
        .identity(command.identity())
        .subtitleTrackPosition(OptionalInt.of(0))
        .position(VIEWER_POSITION);
  }

  // The player cannot switch to French itself, so a stream session starts for it.
  private static StreamSession.StreamSessionBuilder servingOnlyEnglish(
      StreamSession.StreamSessionBuilder session) {
    var decision = session.build().getTranscodeDecision();
    var english = new AudioRendition(ENGLISH_STREAM_INDEX, decision.audioDecision());
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(ENGLISH_STREAM_INDEX)
            .renditions(List.of(english))
            .replacementAudioTrackStreamIndexes(List.of(FRENCH_STREAM_INDEX))
            .build();
    return session
        .mediaProbe(ENGLISH_AND_FRENCH)
        .transcodeDecision(decision.toBuilder().audioDelivery(renditions).build());
  }

  private static TranscodeDecision servingEveryTrackAsARendition(
      StreamSession.StreamSessionBuilder session) {
    var decision = session.build().getTranscodeDecision();
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(ENGLISH_STREAM_INDEX)
            .renditions(
                List.of(
                    new AudioRendition(ENGLISH_STREAM_INDEX, decision.audioDecision()),
                    new AudioRendition(FRENCH_STREAM_INDEX, decision.audioDecision())))
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    return decision.toBuilder().audioDelivery(renditions).build();
  }

  private SwitchPlaybackAudioTrackCommand audioSwitchTo(
      PlaybackSessionSnapshot snapshot, int audioTrackPosition) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(streamIdOf(snapshot))
        .identity(command.identity())
        .audioTrackPosition(audioTrackPosition)
        .position(VIEWER_POSITION)
        .build();
  }

  private void storeTheFirstMediaSegmentOf(PlaybackSessionSnapshot snapshot) {
    storeTheFirstMediaSegmentOf(registrationOf(snapshot));
  }

  private void storeTheFirstMediaSegmentOf(StreamSessionRegistration registration) {
    playback.onMediaSegmentStored(firstMediaSegmentOf(registration));
  }

  private static MediaSegmentStoredEvent firstMediaSegmentOf(
      StreamSessionRegistration registration) {
    return new MediaSegmentStoredEvent(registration, "segment0.m4s");
  }

  private Optional<PlaybackSessionSnapshot> reportTheFormatFailureOf(
      PlaybackSessionSnapshot snapshot, UUID streamSessionId) {
    return playback.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(snapshot.playbackSessionId())
            .streamSessionId(streamSessionId)
            .identity(command.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
  }

  // The copy ran short after every source stream ended, so playback ends there normally.
  private static void findTheNormalEndOf(PlaybackSessionSnapshot snapshot) {
    streamSessionOf(snapshot).tryMarkShortCopy(new ShortCopy(15, Duration.ofSeconds(98), true));
  }

  private void failTheHardwareEncoderOf(StreamSessionRegistration registration) {
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(registration, "default"));
  }

  private void failTheCopyOf(PlaybackSessionSnapshot snapshot) {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(registrationOf(snapshot), UUID.randomUUID(), "default"));
  }

  private static TerminalTranscodeFailureEvent invalidSpecificationOf(
      StreamSessionRegistration registration) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .failure(TranscodeFailure.INVALID_SPECIFICATION)
        .build();
  }

  private void afterThePlaybackSessionChanges(Object event) {
    if (event instanceof PlaybackSessionChangedEvent(var changedId, _)) {
      playback
          .observe(requestFor(changedId))
          .map(PlaybackSessionSnapshot::currentFormatAttempt)
          .ifPresent(readAtEachChange::add);
      liveAtEachChange.add(liveStreamSessions());
    }

    if (onceTheLastStreamSessionIsReady.isEmpty()
        || !(event instanceof PlaybackSessionChangedEvent(var playbackSessionId, _))
        || !lastCreationIsReady(playbackSessionId)) {
      return;
    }

    var hook = onceTheLastStreamSessionIsReady.get();
    onceTheLastStreamSessionIsReady = Optional.empty();
    hook.run();
  }

  private boolean lastCreationIsReady(UUID playbackSessionId) {
    var lastCreation = creations.getLast().registration().streamSessionId();
    return playback
        .access(requestFor(playbackSessionId))
        .filter(snapshot -> snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready)
        .filter(snapshot -> streamIdOf(snapshot).equals(lastCreation))
        .isPresent();
  }

  private PlaybackSessionRequest requestFor(UUID playbackSessionId) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(playbackSessionId)
        .identity(command.identity())
        .build();
  }

  private SwitchPlaybackSubtitleTrackCommand namingTheLastCreation(
      PlaybackSessionSnapshot snapshot) {
    return switchCommand(snapshot)
        .streamSessionId(creations.getLast().registration().streamSessionId())
        .build();
  }

  private StreamSessionSubtitles readStored() {
    var interleaved = whileTheStoredExtractionIsRead;
    whileTheStoredExtractionIsRead = () -> {};
    interleaved.run();
    return stored;
  }

  private PlaybackSessionSnapshot current(PlaybackSessionSnapshot snapshot) {
    return playback.access(playbackRequest(snapshot, command)).orElseThrow();
  }

  private void storeExtraction(SubtitleRendition... textTracks) {
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(textTracks));
  }

  private List<UUID> liveStreamSessions() {
    return streams.getAllSessions().stream().map(StreamSession::getSessionId).toList();
  }

  private static StreamSessionRegistration registrationOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().registration();
  }

  private static UUID streamIdOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().streamSessionId();
  }

  private static StreamSession streamSessionOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private static <R> PlaybackSessionSnapshot accepted(Outcome<PlaybackSessionSnapshot, R> outcome) {
    return outcome.fold(
        snapshot -> snapshot,
        rejections -> {
          throw new AssertionError(rejections);
        });
  }

  private static <R> R rejectionOf(Outcome<PlaybackSessionSnapshot, R> outcome) {
    return outcome.fold(
        snapshot -> {
          throw new AssertionError(snapshot);
        },
        List::getFirst);
  }

  // A file without image tracks, where each track's position is its extraction number.
  private static SubtitleRendition rendition(int trackNumber, String name) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .position(trackNumber)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.empty())
        .build();
  }
}
