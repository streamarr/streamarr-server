package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR 0043's replacement audio tracks: the tracks that get no audio rendition, which only a stream
 * session that replaces the current one plays, as its default track. The switches run over a fake
 * streaming service whose HLS stream sessions each play one track and list the other.
 */
@Tag("UnitTest")
@DisplayName("Audio Replacement Track Tests")
class AudioReplacementTrackTest {

  private static final Duration VIDEO_END = Duration.ofSeconds(100);
  private static final Duration LATE_END = Duration.ofSeconds(130);
  private static final Duration LESS_LATE_END = Duration.ofSeconds(112);
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final int ENGLISH = 0;
  private static final int FRENCH = 1;
  private static final MediaProbe ENGLISH_AND_FRENCH =
      defaultProbeBuilder()
          .duration(LATE_END)
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("ac3").index(2).language(Optional.of("fre")).build()))
          .build();

  private final AudioSessionRig rig = new AudioSessionRig();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(AudioSessionRig.SEGMENT_DURATION)
              .sessionTimeout(Duration.ofSeconds(60))
              .build());
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final List<CreateStreamSessionCommand> creations = new ArrayList<>();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .startRefusals(streams.startRefusals())
          .eventPublisher(events)
          .build();
  private final Deque<Supplier<Optional<CreateStreamSessionRejection>>> startAnswers =
      new ArrayDeque<>();
  private final PlaybackSessionService playbackAnswering =
      playbackServiceBuilder(streams).startRefusals((_, _) -> startAnswers.remove().get()).build();
  private StartPlaybackSessionCommand command = startPlaybackBuilder().build();
  private boolean frenchEncodes = false;
  private Runnable whileTheNextStreamSessionStarts = () -> {};

  @BeforeEach
  void deliverAudioRenditions() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    streams.shapeSessionsByCommand(this::playingOneTrackBesideTheOther);
  }

  @Test
  @DisplayName(
      "Should list a track that ends a segment or more after the video and the default track as a"
          + " replacement audio track")
  void shouldListATrackThatEndsASegmentOrMoreAfterTheVideoAndTheDefaultTrackAsAReplacement() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(1)
                .name("French")
                .languageTag(Optional.of("fr"))
                .mediaEnd(LATE_END)
                .build());
  }

  // The stream session's own media end lies at the default track's end, so each replacement audio
  // track names the end of a stream session that plays it instead.
  @Test
  @DisplayName(
      "Should give each replacement audio track the media end of a stream session that plays it")
  void shouldGiveEachReplacementAudioTrackTheMediaEndOfAStreamSessionThatPlaysIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)),
                    untagged().endTime(Optional.of(LESS_LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .scannedEnds(true)
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getMediaEnd()).isLessThan(LESS_LATE_END);
    assertThat(session.getReplacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(1)
                .name("French")
                .languageTag(Optional.of("fr"))
                .mediaEnd(LATE_END)
                .build(),
            ReplacementAudioTrack.builder()
                .position(2)
                .name("Unknown")
                .languageTag(Optional.empty())
                .mediaEnd(LESS_LATE_END)
                .build());
  }

  // Without scanned ends, French ends a segment or more before the German track, so a stream
  // session
  // that plays French encodes its rendition and pads it up to the media end (ADR 0043).
  @ParameterizedTest(name = "scanned ends: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should give a replacement audio track the media end of the stream session that plays it"
          + " when the track ends before a later track")
  void
      shouldGiveAReplacementAudioTrackTheMediaEndOfTheStreamSessionThatPlaysItWhenTheTrackEndsBeforeALaterTrack(
          boolean scannedEnds) {
    var listed =
        rig.createSession(frenchBeforeALaterGermanTrack(scannedEnds))
            .getReplacementAudioTracks()
            .getFirst();

    var playingFrench =
        rig.createSession(
            frenchBeforeALaterGermanTrack(scannedEnds).audioTrackPosition(OptionalInt.of(FRENCH)));

    assertThat(listed.position()).isEqualTo(FRENCH);
    assertThat(playingFrench.getMediaEnd()).isEqualTo(listed.mediaEnd());
  }

  // The audio renditions and the replacement audio tracks share one menu, so they share one set of
  // names (ADR 0114).
  @Test
  @DisplayName(
      "Should name a replacement audio track apart from an audio rendition whose name it would"
          + " share")
  void shouldNameAReplacementAudioTrackApartFromAnAudioRenditionWhoseNameItWouldShare() {
    var session = rig.createSession(englishBesideALaterEnglishTrack());

    assertThat(session.getReplacementAudioTracks())
        .extracting(ReplacementAudioTrack::name)
        .containsExactly("English · AC-3 5.1 2");
  }

  // A dependent track keeps its position among the file's audio tracks but takes no name.
  @Test
  @DisplayName(
      "Should count a dependent track in a replacement audio track's position but not in its name"
          + " when the dependent track plays in no audio rendition")
  void shouldCountADependentTrackInAReplacementAudioTracksPositionButNotInItsName() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    english("ac3", STEREO)
                        .language(Optional.of("fre"))
                        .endTime(Optional.of(VIDEO_END))
                        .audioProperties(Optional.of(dependent())),
                    track("fre").endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(2)
                .name("French")
                .languageTag(Optional.of("fr"))
                .mediaEnd(LATE_END)
                .build());
  }

  @Test
  @DisplayName(
      "Should name an audio rendition apart from a replacement audio track whose name it would"
          + " share")
  void shouldNameAnAudioRenditionApartFromAReplacementAudioTrackWhoseNameItWouldShare() {
    var session = rig.createSession(englishBesideALaterEnglishTrack());

    var playlist = playlists.generateMultivariantPlaylist(session, "t");

    assertThat(playlist).contains(",NAME=\"English · AC-3 5.1\",");
  }

  @Test
  @DisplayName("Should list no replacement audio track when every audio track has a rendition")
  void shouldListNoReplacementAudioTrackWhenEveryAudioTrackHasARendition() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(VIDEO_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(VIDEO_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list no replacement audio track when the stream session multiplexes its audio")
  void shouldListNoReplacementAudioTrackWhenTheStreamSessionMultiplexesItsAudio() {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks()).isEmpty();
  }

  // A direct-play stream session sends every audio track of the file (ADR 0045).
  @Test
  @DisplayName("Should list no replacement audio track when the stream session plays directly")
  void shouldListNoReplacementAudioTrackWhenTheStreamSessionPlaysDirectly() {
    StreamSession directPlay = directPlaySessionBuilder().transcodeDecision(null).build();

    assertThat(directPlay.getReplacementAudioTracks()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start a stream session that plays the replacement audio track at the viewer's"
          + " position")
  void shouldStartAStreamSessionThatPlaysTheReplacementAudioTrackAtTheViewersPosition() {
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    assertThat(streamIdOf(switched)).isNotEqualTo(streamIdOf(started));
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
  }

  // The replaced stream session ends with its own track's copied audio, and the chosen track runs
  // past that end.
  @Test
  @DisplayName(
      "Should leave the media end of a replacement audio track's stream session to that stream"
          + " session")
  void shouldLeaveTheMediaEndOfAReplacementAudioTracksStreamSessionToThatStreamSession() {
    var started = acceptedPlayback(playback.start(command));

    accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    assertThat(creations.getLast().fixedMediaEnd()).isEmpty();
  }

  // The fixture allows two format attempts, so a switch that spent one would leave none for the
  // failure that follows.
  @Test
  @DisplayName(
      "Should count no format attempt when the viewer switches to a replacement audio track")
  void shouldCountNoFormatAttemptWhenTheViewerSwitchesToAReplacementAudioTrack() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    storeTheFirstMediaSegmentOf(switched);

    failTheCopyOf(switched);

    var recovered = current(started);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
  }

  @Test
  @DisplayName("Should play the replacement audio track in every later format attempt")
  void shouldPlayTheReplacementAudioTrackInEveryLaterFormatAttempt() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    storeTheFirstMediaSegmentOf(switched);

    failTheCopyOf(switched);

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1})
  @DisplayName(
      "Should refuse a replacement audio track whose media end is at or before the viewer's"
          + " position")
  void shouldRefuseAReplacementAudioTrackWhoseMediaEndIsAtOrBeforeTheViewersPosition(
      long secondsPastTheEnd) {
    var started = acceptedPlayback(playback.start(command));

    var outcome =
        playback.switchAudioTrack(
            switchTo(started, FRENCH).position(LATE_END.plusSeconds(secondsPastTheEnd)).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded()));
    assertThat(playback.access(playbackRequest(started, command))).contains(started);
    assertThat(creations).hasSize(1);
  }

  @Test
  @DisplayName("Should start a replacement audio track one second before its media end")
  void shouldStartAReplacementAudioTrackOneSecondBeforeItsMediaEnd() {
    var started = acceptedPlayback(playback.start(command));
    var oneSecondBefore = LATE_END.minusSeconds(1);

    var switched =
        accepted(
            playback.switchAudioTrack(switchTo(started, FRENCH).position(oneSecondBefore).build()));

    assertThat(streamIdOf(switched)).isNotEqualTo(streamIdOf(started));
    assertThat(creations.getLast().startPosition()).contains(oneSecondBefore);
  }

  @Test
  @DisplayName(
      "Should report the chosen audio track when recovery takes over before the switch starts playing")
  void shouldReportTheChosenAudioTrackWhenRecoveryTakesOverBeforeTheSwitchStartsPlaying() {
    var started = acceptedPlayback(playback.start(command));
    storeTheFirstMediaSegmentOf(started);
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);

    var answer = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    var recovered = current(started);
    assertThat(recovered.decisions())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 2);
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(recovered.chosenAudioTrackPosition()).hasValue(FRENCH);
    assertThat(answer.chosenAudioTrackPosition()).hasValue(FRENCH);
    assertThat(started.chosenAudioTrackPosition()).isEmpty();
  }

  @Test
  @DisplayName("Should report no audio choice when the copy fails before the switch arrives")
  void shouldReportNoAudioChoiceWhenTheCopyFailsBeforeTheSwitchArrives() {
    var started = acceptedPlayback(playback.start(command));
    storeTheFirstMediaSegmentOf(started);
    failTheCopyOf(started);

    var refused = rejectionOf(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    var answer = current(started);
    assertThat(refused).isEqualTo(new AudioTrackSwitchRejection.StreamSessionReplaced(answer));
    assertThat(answer.decisions())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 2);
    assertThat(creations.getLast().audioTrackPosition()).isEmpty();
    assertThat(answer.chosenAudioTrackPosition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the earlier explicit audio choice when the failed switch returns to it")
  void shouldReportTheEarlierExplicitAudioChoiceWhenTheFailedSwitchReturnsToIt() {
    var started = acceptedPlayback(playback.start(command));
    var earlier = accepted(playback.switchAudioTrack(switchTo(started, ENGLISH).build()));
    var switched = accepted(playback.switchAudioTrack(switchTo(earlier, FRENCH).build()));
    var returning = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts = () -> returning.set(current(started));

    failTheSpecificationOf(switched);

    var recovered = current(started);
    assertThat(returning.get().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(returning.get().chosenAudioTrackPosition()).isEmpty();
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(recovered.chosenAudioTrackPosition()).hasValue(ENGLISH);
    assertThat(switched.chosenAudioTrackPosition()).hasValue(FRENCH);
  }

  @Test
  @DisplayName(
      "Should keep the stream session when the viewer chooses a track that has a rendition")
  void shouldKeepTheStreamSessionWhenTheViewerChoosesATrackThatHasARendition() {
    var started = acceptedPlayback(playback.start(command));

    var unchanged = accepted(playback.switchAudioTrack(switchTo(started, ENGLISH).build()));

    assertThat(unchanged.currentFormatAttempt()).isEqualTo(started.currentFormatAttempt());
    assertThat(unchanged.chosenAudioTrackPosition()).hasValue(ENGLISH);
    assertThat(creations).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 2})
  @DisplayName("Should refuse an audio track that the file does not have during HLS")
  void shouldRefuseAnAudioTrackThatTheFileDoesNotHaveDuringHls(int trackPosition) {
    var started = acceptedPlayback(playback.start(command));

    var outcome = playback.switchAudioTrack(switchTo(started, trackPosition).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackNotInFile()));
    assertThat(creations).hasSize(1);
  }

  // The client read the id of a format attempt whose stream session is not ready yet.
  @Test
  @DisplayName(
      "Should start no replacement audio track when the client names a format attempt that still"
          + " starts")
  void shouldStartNoReplacementAudioTrackWhenTheClientNamesAFormatAttemptThatStillStarts() {
    var started = acceptedPlayback(playback.start(command));
    var duringTheStart = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts =
        () ->
            duringTheStart.set(
                accepted(
                    playback.switchAudioTrack(
                        switchTo(started, FRENCH)
                            .streamSessionId(creations.getLast().registration().streamSessionId())
                            .build())));

    failTheCopyOf(started);

    assertThat(duringTheStart.get().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(creations).hasSize(2);
    assertThat(creations.getLast().audioTrackPosition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse an audio switch when it names a replaced stream session while another switch"
          + " starts")
  void shouldRefuseAnAudioSwitchWhenItNamesAReplacedStreamSessionWhileAnotherSwitchStarts() {
    var started = acceptedPlayback(playback.start(command));
    var french = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    storeTheFirstMediaSegmentOf(french);
    var late = new AtomicReference<Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection>>();
    whileTheNextStreamSessionStarts =
        () -> late.set(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    accepted(playback.switchAudioTrack(switchTo(french, ENGLISH).build()));

    assertThat(rejectionOf(late.get()))
        .isInstanceOfSatisfying(
            AudioTrackSwitchRejection.StreamSessionReplaced.class,
            refused ->
                assertThat(streamIdOf(refused.playbackSession())).isEqualTo(streamIdOf(french)));
  }

  @Test
  @DisplayName(
      "Should refuse turning subtitles off when it names a replaced stream session while an audio"
          + " switch starts")
  void shouldRefuseTurningSubtitlesOffWhenItNamesAReplacedStreamSessionWhileAnAudioSwitchStarts() {
    var started = acceptedPlayback(playback.start(command));
    var french = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    storeTheFirstMediaSegmentOf(french);
    var subtitles =
        new SubtitleTrackSwitcher(
            playback,
            new ReplacementSubtitleTracks(
                (_, _) -> StreamSessionSubtitles.none(), new FakeMediaFileRepository()));
    var late =
        new AtomicReference<Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection>>();
    whileTheNextStreamSessionStarts =
        () ->
            late.set(
                subtitles.switchSubtitleTrack(
                    SwitchPlaybackSubtitleTrackCommand.builder()
                        .playbackSessionId(started.playbackSessionId())
                        .streamSessionId(streamIdOf(started))
                        .identity(command.identity())
                        .subtitleTrackPosition(OptionalInt.empty())
                        .position(VIEWER_POSITION)
                        .build()));

    accepted(playback.switchAudioTrack(switchTo(french, ENGLISH).build()));

    assertThat(rejectionOf(late.get()))
        .isInstanceOfSatisfying(
            SubtitleTrackSwitchRejection.StreamSessionReplaced.class,
            refused ->
                assertThat(streamIdOf(refused.playbackSession())).isEqualTo(streamIdOf(french)));
  }

  // An HLS stream session plays any audio track it lists, so no direct-play reason applies.
  @Test
  @DisplayName(
      "Should name no direct-play reason in the decision of a replacement audio track's stream"
          + " session")
  void shouldNameNoDirectPlayReasonInTheDecisionOfAReplacementAudioTracksStreamSession() {
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    assertThat(switched.decisions().getLast().reasons())
        .isEqualTo(streamSessionOf(switched).getTranscodeDecision().reasons());
  }

  // Original that reaches an encode plays it in Auto (ADR 0052). Auto plays an encode as it is.
  @ParameterizedTest(name = "{0}")
  @MethodSource("choicesWhenTheReplacementEncodes")
  @DisplayName(
      "Should play the choice that an encode allows when the replacement audio track's stream"
          + " session encodes")
  void shouldPlayTheChoiceThatAnEncodeAllowsWhenTheReplacementAudioTracksStreamSessionEncodes(
      VideoQuality chosen, Optional<PlaybackFormatChange> formatChange) {
    command =
        startPlaybackBuilder().options(StreamingOptions.builder().quality(chosen).build()).build();
    frenchEncodes = true;
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).isEqualTo(formatChange);
  }

  private static Stream<Arguments> choicesWhenTheReplacementEncodes() {
    return Stream.of(
        Arguments.of(VideoQuality.AUTO, Optional.empty()),
        Arguments.of(
            VideoQuality.ORIGINAL, Optional.of(PlaybackFormatChange.AUDIO_TRACK_SWITCHED)));
  }

  @Test
  @DisplayName(
      "Should end an encoding stream session before the replacement audio track starts when the"
          + " worker has one slot")
  void
      shouldEndAnEncodingStreamSessionBeforeTheReplacementAudioTrackStartsWhenTheWorkerHasOneSlot() {
    var encoding = startEncodingAfterAFailedCopy();
    streams.limitEncodingStreamSessionsTo(1);

    var switched = accepted(playback.switchAudioTrack(switchTo(encoding, FRENCH).build()));

    assertThat(switched.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(creations.getLast().fixedMediaEnd()).isEmpty();
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
  }

  enum FailedReplacement {
    REFUSED,
    STARTUP_FAILURE,
    TRACK_ENDED
  }

  @ParameterizedTest
  @EnumSource(FailedReplacement.class)
  @DisplayName(
      "Should announce the pending return before starting the earlier audio track when a switch fails")
  void shouldAnnounceThePendingReturnBeforeStartingTheEarlierAudioTrackWhenASwitchFails(
      FailedReplacement failure) throws Exception {
    var encoding = startEncodingAfterAFailedCopy();
    var request = playbackRequest(encoding, command);
    var change = new PlaybackSessionChangedEvent(encoding.playbackSessionId());
    Optional<SwitchedTrack> expectedFailure =
        failure == FailedReplacement.STARTUP_FAILURE
            ? Optional.of(SwitchedTrack.AUDIO)
            : Optional.empty();
    events.clear();
    var starting = new CompletableFuture<StreamSessionRegistration>();
    var release = new CompletableFuture<Void>();
    streams.shapeSessionsByCommand((creation, session) -> {
      var shaped = playingOneTrackBesideTheOther(creation, session);
      if (creation.audioTrackPosition().isEmpty()) {
        starting.complete(creation.registration());
        release.orTimeout(10, TimeUnit.SECONDS).join();
        return shaped;
      }

      if (failure == FailedReplacement.TRACK_ENDED) {
        return shaped.startPosition(VIEWER_POSITION).fixedMediaEnd(Optional.of(VIEWER_POSITION));
      }

      return shaped;
    });
    if (failure == FailedReplacement.REFUSED) {
      streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    }

    if (failure == FailedReplacement.STARTUP_FAILURE) {
      streams.whileNextSessionStarts(() -> {
        throw new TranscodeException("Worker unavailable");
      });
    }

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var answer =
          executor.submit(() -> playback.switchAudioTrack(switchTo(encoding, FRENCH).build()));
      StreamSessionRegistration returning;
      try {
        returning = starting.get(10, TimeUnit.SECONDS);
        assertThat(returning).isNotEqualTo(creations.get(creations.size() - 2).registration());
        var observed = playback.observe(request).orElseThrow();
        assertThat(observed.currentFormatAttempt())
            .isEqualTo(new PlaybackFormatAttempt.Pending(returning));
        assertThat(observed.trackSwitchFailure()).isEqualTo(expectedFailure);
        assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
            .containsExactly(change, change);
      } finally {
        release.complete(null);
      }

      assertThat(answer.get(10, TimeUnit.SECONDS)).isInstanceOf(Outcome.Rejected.class);
      var result = current(encoding);
      assertThat(result.trackSwitchFailure()).isEqualTo(expectedFailure);
      var settled = result.currentFormatAttempt();
      assertThat(settled).isInstanceOf(PlaybackFormatAttempt.Ready.class);
      assertThat(settled.registration()).isEqualTo(returning);
      assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
          .containsExactly(change, change, change);
    }
  }

  @Test
  @DisplayName(
      "Should start the earlier audio track again when the replacement of an encode is refused")
  void shouldStartTheEarlierAudioTrackAgainWhenTheReplacementOfAnEncodeIsRefused() {
    var encoding = startEncodingAfterAFailedCopy();
    var refusal = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(refusal);

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionRefused(refusal)));
    assertThat(creations.getLast().audioTrackPosition()).isEmpty();
    assertThat(creations.getLast().fixedMediaEnd()).contains(VIDEO_END);
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(current(encoding).trackSwitchFailure()).isEmpty();
  }

  // A copy uses no hardware encoder, so the playback session ignores the worker's report that one
  // failed, during a switch as at any other time.
  @Test
  @DisplayName(
      "Should complete the switch with the chosen audio track when the worker reports a hardware"
          + " encoder failure of the replaced copy while the replacement starts")
  void shouldCompleteTheSwitchWhenTheWorkerReportsAHardwareEncoderFailureOfTheReplacedCopy() {
    var started = acceptedPlayback(playback.start(command));
    whileTheNextStreamSessionStarts =
        () ->
            playback.onRequestedVariantHardwareEncoderFailed(
                new RequestedVariantHardwareEncoderFailedEvent(registrationOf(started), "default"));

    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    assertThat(streamIdOf(switched))
        .isEqualTo(creations.getLast().registration().streamSessionId());
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
  }

  // No stream session plays once playback ended, so no switch can play the chosen track.
  @Test
  @DisplayName(
      "Should refuse the switch with the failure that ended playback when the viewer switches"
          + " audio tracks after playback ended")
  void shouldRefuseTheSwitchWithTheFailureThatEndedPlaybackWhenTheViewerSwitchesAfterItEnded() {
    var started = acceptedPlayback(playback.start(command));
    failTheSpecificationOf(started);

    var outcome = playback.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(
                new AudioTrackSwitchRejection.PlaybackSessionFailed(
                    new PlaybackSessionFailure.InvalidSpecification())));
    assertThat(creations).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should refuse the switch with the failure that ended playback when the switch names a"
          + " stream session that playback replaced before it ended")
  void shouldRefuseTheSwitchWithTheFailureThatEndedPlaybackWhenItNamesAReplacedStreamSession() {
    var started = acceptedPlayback(playback.start(command));
    failTheCopyOf(started);
    failTheSpecificationOf(current(started));

    var outcome = playback.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(
                new AudioTrackSwitchRejection.PlaybackSessionFailed(
                    new PlaybackSessionFailure.InvalidSpecification())));
  }

  // A replacement counts as starting until it stores its first media segment, so a job failure
  // before then returns to the earlier audio track (ADR 0106).
  @Test
  @DisplayName(
      "Should start the earlier audio track again at the viewer's position when the replacement"
          + " audio track's stream session fails before its first media segment")
  void shouldStartTheEarlierAudioTrackAgainWhenTheReplacementFailsBeforeItsFirstSegment() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    failTheSpecificationOf(switched);

    assertThat(streamIdOf(current(started))).isNotEqualTo(streamIdOf(switched));
    assertThatTheEarlierAudioTrackPlaysAgain(started);
  }

  // A second switch's replacement starts beside the first switch's stream session and is
  // refused, so the first one still counts as starting.
  @Test
  @DisplayName(
      "Should start the earlier audio track again when the replacement fails before its first"
          + " media segment after a second switch's replacement was refused")
  void shouldStartTheEarlierAudioTrackAgainWhenTheReplacementFailsAfterASecondSwitchWasRefused() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    var refusal = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(refusal);
    var secondSwitch = playback.switchAudioTrack(switchTo(switched, ENGLISH).build());

    failTheSpecificationOf(switched);

    assertThat(secondSwitch)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionRefused(refusal)));
    assertThatTheEarlierAudioTrackPlaysAgain(started);
  }

  // The first switch's call still ends the replaced stream session while its replacement returns,
  // the viewer switches again from the earlier track, and that replacement returns too.
  @Test
  @DisplayName(
      "Should refuse a switch whose replacement returned while the replaced stream session ended,"
          + " when a later switch's replacement returned as well")
  void shouldRefuseASwitchWhoseReplacementReturnedWhenALaterSwitchReturnedAsWell() {
    var started = acceptedPlayback(playback.start(command));
    streams.beforeNextEnd(() -> {
      failTheSpecificationOf(current(started));
      var again = accepted(playback.switchAudioTrack(switchTo(current(started), FRENCH).build()));
      failTheSpecificationOf(again);
    });

    var outcome = playback.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThatTheEarlierAudioTrackPlaysAgain(started);
  }

  @Test
  @DisplayName(
      "Should refuse a switch with its own failure when its replacement returned and a later"
          + " switch's earlier track cannot start")
  void shouldRefuseASwitchWithItsOwnFailureWhenALaterSwitchsEarlierTrackCannotStart() {
    var started = acceptedPlayback(playback.start(command));
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.beforeNextEnd(() -> {
      failTheSpecificationOf(current(started));
      var again = accepted(playback.switchAudioTrack(switchTo(current(started), FRENCH).build()));
      streams.rejectNextCreation(noCapacity);
      failTheSpecificationOf(again);
    });

    var outcome = playback.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(current(started).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(noCapacity)));
  }

  // The worker retries a job that FFmpeg fails, so a failure that it gives up on reaches the
  // playback session as the client's report once the client's segment request ends (ADR 0052).
  @Test
  @DisplayName(
      "Should start the earlier audio track again when the client reports that the replacement"
          + " audio track's stream session failed before its first media segment")
  void shouldStartTheEarlierAudioTrackAgainWhenTheClientReportsTheReplacementFailed() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));

    var reported =
        playback
            .reportFormatFailure(
                ReportPlaybackFormatFailureCommand.builder()
                    .playbackSessionId(switched.playbackSessionId())
                    .streamSessionId(streamIdOf(switched))
                    .identity(command.identity())
                    .reason(PlaybackFormatFailure.DECODE_ERROR)
                    .build())
            .orElseThrow();

    assertThat(streamIdOf(reported)).isNotEqualTo(streamIdOf(switched));
    assertThat(reported.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThatTheEarlierAudioTrackPlaysAgain(started);
  }

  @Test
  @DisplayName(
      "Should keep subtitles off when the viewer turned them off before the replacement audio"
          + " track's stream session failed")
  void shouldKeepSubtitlesOffWhenTheViewerTurnedThemOffBeforeTheReplacementFailed() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    var subtitles =
        new SubtitleTrackSwitcher(
            playback,
            new ReplacementSubtitleTracks(
                (_, _) -> StreamSessionSubtitles.none(), new FakeMediaFileRepository()));
    subtitles.switchSubtitleTrack(
        SwitchPlaybackSubtitleTrackCommand.builder()
            .playbackSessionId(switched.playbackSessionId())
            .streamSessionId(streamIdOf(switched))
            .identity(command.identity())
            .subtitleTrackPosition(OptionalInt.empty())
            .position(VIEWER_POSITION)
            .build());

    failTheSpecificationOf(switched);

    assertThat(creations.getLast().subtitleTrackChoice()).isEqualTo(new SubtitleTrackChoice.Off());
    assertThatTheEarlierAudioTrackPlaysAgain(started);
  }

  // The transcode worker went away after admission chose it and before the job reached it.
  @Test
  @DisplayName(
      "Should start the earlier audio track again when the transcode of the replacement of an"
          + " encode cannot start")
  void shouldStartTheEarlierAudioTrackAgainWhenTheReplacementOfAnEncodeCannotStart() {
    var encoding = startEncodingAfterAFailedCopy();
    whileTheNextStreamSessionStarts =
        () -> {
          throw new TranscodeException("No connected transcode worker can run this variant");
        };

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThatTheEarlierAudioTrackPlaysAgain(encoding);
  }

  @Test
  @DisplayName(
      "Should end playback with the earlier audio track's failure when the replacement of an"
          + " encode fails and the earlier track cannot start either")
  void shouldEndPlaybackWithTheEarlierTracksFailureWhenItCannotStartAfterTheReplacementFails() {
    var encoding = startEncodingAfterAFailedCopy();
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    whileTheNextStreamSessionStarts =
        () -> {
          streams.rejectNextCreation(noCapacity);
          throw new TranscodeException("No connected transcode worker can run this variant");
        };

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    var ended = new PlaybackSessionFailure.CreationRejected(noCapacity);
    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionFailed(ended)));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ended));
    assertThat(liveStreamSessions()).isEmpty();
  }

  // Choosing English again names English instead of the default track, and the stream session
  // that replaces the earlier track's failed one still plays English.
  @Test
  @DisplayName(
      "Should keep naming the audio switch when the viewer chose the earlier track again before"
          + " its stream session failed")
  void shouldKeepNamingTheAudioSwitchWhenTheViewerChoseTheEarlierTrackAgainBeforeItFailed() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    reportADecodeErrorIn(switched);
    var returned = current(started);
    var chosenAgain = accepted(playback.switchAudioTrack(switchTo(returned, ENGLISH).build()));

    reportADecodeErrorIn(chosenAgain);

    var recovered = current(started);
    assertThat(streamIdOf(chosenAgain)).isEqualTo(streamIdOf(returned));
    assertThat(streamIdOf(recovered)).isNotEqualTo(streamIdOf(returned));
    assertThat(creations.getLast().audioTrackPosition()).hasValue(ENGLISH);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
  }

  // A second switch to French holds back the failure of the earlier track's stream session, and
  // the recovery from that failure plays French. The first switch's failure no longer describes
  // what plays.
  @Test
  @DisplayName(
      "Should name no track switch failure when the recovery of the earlier audio track plays the"
          + " track that the failed switch chose")
  void shouldNameNoTrackSwitchFailureWhenTheRecoveryOfTheEarlierTrackPlaysTheSwitchsTrack() {
    var started = acceptedPlayback(playback.start(command));
    var switched = accepted(playback.switchAudioTrack(switchTo(started, FRENCH).build()));
    reportADecodeErrorIn(switched);
    var returned = current(started);
    whileTheNextStreamSessionStarts =
        () -> {
          reportADecodeErrorIn(returned);
          throw new TranscodeException("No connected transcode worker can run this variant");
        };

    var again = playback.switchAudioTrack(switchTo(returned, FRENCH).build());

    var recovered = current(started);
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(again).isInstanceOf(Outcome.Accepted.class);
    assertThat(streamIdOf(recovered)).isNotEqualTo(streamIdOf(returned));
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(recovered.trackSwitchFailure()).isEmpty();
  }

  // No transcode slot is free after the encode ended, so the earlier track is refused as the
  // replacement was, and the refusal no longer describes what plays.
  @Test
  @DisplayName(
      "Should end playback with the earlier audio track's failure when the replacement of an"
          + " encode is refused and the earlier track is refused too")
  void shouldEndPlaybackWithTheEarlierTracksFailureWhenItIsRefusedAfterTheReplacementWasRefused() {
    var encoding = startEncodingAfterAFailedCopy();
    streams.limitEncodingStreamSessionsTo(0);

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    var ended =
        new PlaybackSessionFailure.CreationRejected(
            new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionFailed(ended)));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ended));
    assertThat(liveStreamSessions()).isEmpty();
  }

  // An encode ends before its replacement starts, so a refusal that is certain has to come first.
  @Test
  @DisplayName("Should keep an encode playing when its file can no longer start a stream session")
  void shouldKeepAnEncodePlayingWhenItsFileCanNoLongerStartAStreamSession() {
    var encoding = startEncodingAfterAFailedCopy();
    var gone = new CreateStreamSessionRejection.MediaFileNotFound(command.mediaFileId());
    streams.refuseEveryStart(gone);

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionRefused(gone)));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(encoding));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(current(encoding).chosenAudioTrackPosition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep an encode playing when a subtitle switch may not start a stream session")
  void shouldKeepEncodePlayingWhenSubtitleSwitchMayNotStartStreamSession() {
    var encoding = startEncodingAfterAFailedCopy();
    var gone = new CreateStreamSessionRejection.MediaFileNotFound(command.mediaFileId());
    streams.refuseEveryStart(gone);

    var outcome =
        playback.switchSubtitleTrack(
            SwitchPlaybackSubtitleTrackCommand.builder()
                .playbackSessionId(encoding.playbackSessionId())
                .streamSessionId(streamIdOf(encoding))
                .identity(command.identity())
                .subtitleTrackPosition(OptionalInt.of(0))
                .position(VIEWER_POSITION)
                .build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new SubtitleTrackSwitchRejection.StreamSessionRefused(gone)));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(encoding));
  }

  // The workers can take a while to say where the copied audio ends.
  @Test
  @DisplayName("Should keep an encode playing when its file is refused while the switch looks up")
  void shouldKeepEncodePlayingWhenItsFileIsRefusedWhileSwitchLooksUp() {
    letFrenchEndAtTheViewer();
    var encoding = startEncodingAfterAFailedCopy();
    var gone = new CreateStreamSessionRejection.MediaFileNotFound(command.mediaFileId());
    streams.duringNextCopiedAudioEnd(() -> streams.refuseEveryStart(gone));

    var outcome = playback.switchAudioTrack(switchTo(encoding, FRENCH).build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionRefused(gone)));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(encoding));
  }

  @Test
  @DisplayName(
      "Should start the switch when a second look-up follows a refusal that no longer holds")
  void shouldStartSwitchWhenSecondLookUpFollowsRefusalThatNoLongerHolds() {
    letFrenchEndAtTheViewer();
    var started = acceptedPlayback(playbackAnswering.start(command));
    answerWhileSubtitlesTurnOff(started, Optional.of(gone()));
    startAnswers.add(Optional::empty);

    var outcome = playbackAnswering.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(startAnswers).isEmpty();
    assertThat(creations.getLast().audioTrackPosition()).hasValue(FRENCH);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(accepted(outcome)));
    assertThat(streamIdOf(accepted(outcome))).isNotEqualTo(streamIdOf(started));
  }

  @Test
  @DisplayName("Should keep what plays when the switch is refused after a second look-up")
  void shouldKeepWhatPlaysWhenSwitchIsRefusedAfterSecondLookUp() {
    letFrenchEndAtTheViewer();
    var started = acceptedPlayback(playbackAnswering.start(command));
    answerWhileSubtitlesTurnOff(started, Optional.empty());
    startAnswers.add(() -> Optional.of(gone()));

    var outcome = playbackAnswering.switchAudioTrack(switchTo(started, FRENCH).build());

    assertThat(startAnswers).isEmpty();
    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionRefused(gone())));
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  private CreateStreamSessionRejection gone() {
    return new CreateStreamSessionRejection.MediaFileNotFound(command.mediaFileId());
  }

  // Turning subtitles off changes what the workers are asked, so the switch looks up again.
  private void answerWhileSubtitlesTurnOff(
      PlaybackSessionSnapshot playing, Optional<CreateStreamSessionRejection> refusal) {
    startAnswers.add(() -> {
      turnSubtitlesOff(playbackAnswering, playing);
      return refusal;
    });
  }

  private void turnSubtitlesOff(PlaybackSessionService service, PlaybackSessionSnapshot playing) {
    service.switchSubtitleTrack(
        SwitchPlaybackSubtitleTrackCommand.builder()
            .playbackSessionId(playing.playbackSessionId())
            .streamSessionId(streamIdOf(playing))
            .identity(command.identity())
            .subtitleTrackPosition(OptionalInt.empty())
            .position(VIEWER_POSITION)
            .build());
  }

  // Beyond the end that the probe states for the track, only the workers know where it ends.
  private void letFrenchEndAtTheViewer() {
    var english = ENGLISH_AND_FRENCH.streams().getFirst();
    var french = audioStreamBuilder("ac3").index(2).endTime(Optional.of(VIEWER_POSITION)).build();
    var frenchEndsEarly = ENGLISH_AND_FRENCH.toBuilder().streams(List.of(english, french)).build();
    streams.shapeSessionsByCommand((creation, session) ->
        playingOneTrackBesideTheOther(creation, session).mediaProbe(frenchEndsEarly));
  }

  @Test
  @DisplayName("Should not ask whether a stream session may start when the track plays already")
  void shouldNotAskWhetherStreamSessionMayStartWhenTrackPlaysAlready() {
    var undecided =
        playbackServiceBuilder(streams)
            .startRefusals((_, _) -> {
              throw new AuthorizationUnavailableException();
            })
            .build();
    var started = acceptedPlayback(undecided.start(command));

    var outcome = undecided.switchAudioTrack(switchTo(started, ENGLISH).build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(started));
  }

  private void assertThatTheEarlierAudioTrackPlaysAgain(PlaybackSessionSnapshot before) {
    var restarted = current(before);
    assertThat(restarted.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(creations.getLast().audioTrackPosition()).isEmpty();
    assertThat(creations.getLast().fixedMediaEnd()).contains(VIDEO_END);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(restarted.formatAttemptCount()).isEqualTo(before.formatAttemptCount());
    assertThat(restarted.chosenAudioTrackPosition()).isEmpty();
    assertThat(restarted.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(restarted));
  }

  // Each stream session plays the chosen track, English unless the command names another, and
  // lists the other track as a replacement audio track. Its copied audio ends with the video.
  private StreamSession.StreamSessionBuilder playingOneTrackBesideTheOther(
      CreateStreamSessionCommand creation, StreamSession.StreamSessionBuilder session) {
    creations.add(creation);
    var interleaved = whileTheNextStreamSessionStarts;
    whileTheNextStreamSessionStarts = () -> {};
    interleaved.run();
    var played = creation.audioTrackPosition().orElse(ENGLISH);
    var decision = session.build().getTranscodeDecision();
    if (played == FRENCH && frenchEncodes) {
      decision = fullTranscodeDecision("h264");
    }

    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(streamIndexAt(played))
            .renditions(
                List.of(new AudioRendition(streamIndexAt(played), decision.audioDecision())))
            .replacementAudioTrackStreamIndexes(List.of(streamIndexAt(FRENCH - played)))
            .build();
    return session
        .mediaProbe(ENGLISH_AND_FRENCH)
        .fixedMediaEnd(Optional.of(VIDEO_END))
        .transcodeDecision(decision.toBuilder().audioDelivery(renditions).build());
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder
      englishBesideALaterEnglishTrack() {
    return sessionWith(
            english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
            english("ac3", SURROUND).endTime(Optional.of(LATE_END)))
        .videoEnd(Optional.of(VIDEO_END))
        .probe(defaultProbeBuilder().duration(LATE_END))
        .declaration(declaring(upTo(AudioCodec.AC3, 6)));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder frenchBeforeALaterGermanTrack(
      boolean scannedEnds) {
    return sessionWith(
            english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
            track("fre").endTime(Optional.of(LESS_LATE_END)),
            track("ger").endTime(Optional.of(LATE_END)))
        .videoEnd(Optional.of(VIDEO_END))
        .probe(defaultProbeBuilder().duration(LATE_END))
        .scannedEnds(scannedEnds)
        .declaration(declaring(upTo(AudioCodec.AC3, 6)));
  }

  private static int streamIndexAt(int trackPosition) {
    return trackPosition + 1;
  }

  // The copy fails, and the format attempt after it encodes.
  private PlaybackSessionSnapshot startEncodingAfterAFailedCopy() {
    var started = acceptedPlayback(playback.start(command));
    failTheCopyOf(started);
    return current(started);
  }

  private SwitchPlaybackAudioTrackCommand.SwitchPlaybackAudioTrackCommandBuilder switchTo(
      PlaybackSessionSnapshot snapshot, int trackPosition) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(streamIdOf(snapshot))
        .identity(command.identity())
        .audioTrackPosition(trackPosition)
        .position(VIEWER_POSITION);
  }

  private void storeTheFirstMediaSegmentOf(PlaybackSessionSnapshot snapshot) {
    playback.onMediaSegmentStored(
        new MediaSegmentStoredEvent(registrationOf(snapshot), "segment0.m4s"));
  }

  private void failTheSpecificationOf(PlaybackSessionSnapshot snapshot) {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(registrationOf(snapshot))
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  private void reportADecodeErrorIn(PlaybackSessionSnapshot snapshot) {
    playback.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(snapshot.playbackSessionId())
            .streamSessionId(streamIdOf(snapshot))
            .identity(command.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
  }

  private void failTheCopyOf(PlaybackSessionSnapshot snapshot) {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(registrationOf(snapshot), UUID.randomUUID(), "default"));
  }

  private PlaybackSessionSnapshot current(PlaybackSessionSnapshot snapshot) {
    return playback.access(playbackRequest(snapshot, command)).orElseThrow();
  }

  private StreamSession streamSessionOf(PlaybackSessionSnapshot snapshot) {
    return streams.getAllSessions().stream()
        .filter(session -> session.getStreamSessionId().equals(streamIdOf(snapshot)))
        .findFirst()
        .orElseThrow();
  }

  private List<UUID> liveStreamSessions() {
    return streams.getAllSessions().stream().map(StreamSession::getStreamSessionId).toList();
  }

  private static StreamSessionRegistration registrationOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().registration();
  }

  private static UUID streamIdOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().streamSessionId();
  }

  private static PlaybackSessionSnapshot accepted(
      Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> outcome) {
    return outcome.fold(
        snapshot -> snapshot,
        rejections -> {
          throw new AssertionError(rejections);
        });
  }

  private static StreamInfo.StreamInfoBuilder track(String language) {
    return english("ac3", SURROUND).language(Optional.of(language));
  }

  private static AudioStreamProperties dependent() {
    return AudioStreamProperties.builder()
        .channelLayout(Optional.of(STEREO.name()))
        .dependent(true)
        .build();
  }

  private static StreamInfo.StreamInfoBuilder untagged() {
    return english("ac3", SURROUND).language(Optional.empty());
  }
}
