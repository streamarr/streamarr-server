package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final UnaryOperator<StreamSession.StreamSessionBuilder> AS_DIRECT_PLAY =
      session -> session.delivery(StreamDelivery.DIRECT_PLAY).sourceContainer(SourceContainer.MP4);

  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private StartPlaybackSessionCommand command = startPlaybackBuilder().build();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final List<CreateStreamSessionCommand> creations = new ArrayList<>();
  private final PlaybackSessionService playback = playbackServiceBuilder(streams).build();
  private final SubtitleTrackSwitcher switcher =
      new SubtitleTrackSwitcher(playback, new ReplacementSubtitleTracks((_, _) -> stored));
  private UnaryOperator<StreamSession.StreamSessionBuilder> nextShape = session -> session;
  private Runnable whileTheNextStreamSessionStarts = () -> {};

  @BeforeEach
  void startEachStreamSessionOnTheExtractionStoredThen() {
    streams.shapeSessionsByCommand(
        (creation, session) -> {
          creations.add(creation);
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
    assertThat(creations.getLast().subtitleTrackNumber()).hasValue(1);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(liveStreamSessions()).containsExactly(replacement.getSessionId());
  }

  // The fixture allows two format attempts, so a switch that spent one would leave none for the
  // failure that follows.
  @Test
  @DisplayName("Should count no format attempt when the viewer switches subtitle tracks")
  void shouldCountNoFormatAttemptWhenTheViewerSwitchesSubtitleTracks() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var switched = accepted(switchTo(started, OptionalInt.of(0)));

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

    failTheCopyOf(switched);

    assertThat(creations).hasSize(3);
    assertThat(creations.getLast().subtitleTrackNumber()).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should let the Profile's preferences choose the subtitle track when the viewer names none")
  void shouldLetTheProfilesPreferencesChooseTheSubtitleTrackWhenTheViewerNamesNone() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(started, OptionalInt.empty()));

    assertThat(streamSessionOf(switched).getSubtitles().renditions()).containsExactly(ENGLISH);
    assertThat(creations.getLast().subtitleTrackNumber()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the stream session when no subtitle extraction is stored")
  void shouldKeepTheStreamSessionWhenNoSubtitleExtractionIsStored() {
    var started = acceptedPlayback(playback.start(command));

    var switched = accepted(switchTo(started, OptionalInt.empty()));

    assertThat(streamIdOf(switched)).isEqualTo(streamIdOf(started));
    assertThat(creations).hasSize(1);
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
  @DisplayName("Should keep the stream session when the client names one that is not current")
  void shouldKeepTheStreamSessionWhenTheClientNamesOneThatIsNotCurrent() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);

    var switched =
        accepted(
            switcher.switchSubtitleTrack(
                switchCommand(started).streamSessionId(UUID.randomUUID()).build()));

    assertThat(streamIdOf(switched)).isEqualTo(streamIdOf(started));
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
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(streamIdOf(started), "default"));
    var continued = current(started);
    storeExtraction(ENGLISH);

    var switched = accepted(switchTo(continued, OptionalInt.of(0)));

    assertThat(creations.get(1).softwareEncodeCodecFamily()).contains("h264");
    assertThat(creations.getLast().softwareEncodeCodecFamily()).contains("h264");
    assertThat(creations.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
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
  @DisplayName("Should keep the replaced stream session playing when the replacement is refused")
  void shouldKeepTheReplacedStreamSessionPlayingWhenTheReplacementIsRefused() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable(2);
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
    assertThat(creations.getLast().subtitleTrackNumber()).hasValue(0);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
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

  @Test
  @DisplayName(
      "Should recover from the worker's failure with the chosen track when the replacement is"
          + " refused")
  void shouldRecoverFromTheWorkersFailureWithTheChosenTrackWhenTheReplacementIsRefused() {
    var started = acceptedPlayback(playback.start(command));
    storeExtraction(ENGLISH);
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(started);
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable(2));

    var recovered = accepted(switchTo(started, OptionalInt.of(0)));

    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(creations.getLast().subtitleTrackNumber()).hasValue(0);
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(recovered));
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
    assertThat(creations.getLast().subtitleTrackNumber()).hasValue(0);
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(switched.formatAttemptCount()).isEqualTo(encoding.formatAttemptCount());
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(switched));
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
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable(1);
    streams.rejectNextCreation(noCapacity);

    var outcome = switchTo(encoding, OptionalInt.of(0));

    var restarted = current(encoding);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionRefused(noCapacity));
    assertThat(creations.getLast().subtitleTrackNumber()).isEmpty();
    assertThat(creations.getLast().startPosition()).contains(VIEWER_POSITION);
    assertThat(restarted.formatAttemptCount()).isEqualTo(encoding.formatAttemptCount());
    assertThat(liveStreamSessions()).containsExactly(streamIdOf(restarted));
  }

  @Test
  @DisplayName(
      "Should end playback with the refusal when the earlier subtitle choice cannot start again"
          + " either")
  void shouldEndPlaybackWithTheRefusalWhenTheEarlierSubtitleChoiceCannotStartAgainEither() {
    var encoding = startEncodingAfterAFailedCopy();
    storeExtraction(ENGLISH);
    var noCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable(1);
    streams.rejectNextCreation(noCapacity);
    whileTheNextStreamSessionStarts = () -> streams.rejectNextCreation(noCapacity);

    var outcome = switchTo(encoding, OptionalInt.of(0));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new SubtitleTrackSwitchRejection.StreamSessionRefused(noCapacity));
    assertThat(current(encoding).currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(noCapacity)));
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

  private PlaybackSessionSnapshot startOriginalDirectPlay() {
    command =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    nextShape = AS_DIRECT_PLAY;
    return acceptedPlayback(playback.start(command));
  }

  private Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchTo(
      PlaybackSessionSnapshot snapshot, OptionalInt subtitleTrackNumber) {
    return switcher.switchSubtitleTrack(
        switchCommand(snapshot).subtitleTrackNumber(subtitleTrackNumber).build());
  }

  private SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder
      switchCommand(PlaybackSessionSnapshot snapshot) {
    return SwitchPlaybackSubtitleTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(streamIdOf(snapshot))
        .identity(command.identity())
        .subtitleTrackNumber(OptionalInt.of(0))
        .position(VIEWER_POSITION);
  }

  private void failTheCopyOf(PlaybackSessionSnapshot snapshot) {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(streamIdOf(snapshot), UUID.randomUUID(), "default"));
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

  private static UUID streamIdOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().streamSessionId();
  }

  private static StreamSession streamSessionOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private static PlaybackSessionSnapshot accepted(
      Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> outcome) {
    return outcome.fold(
        snapshot -> snapshot,
        rejections -> {
          throw new AssertionError(rejections);
        });
  }

  private static SubtitleTrackSwitchRejection rejectionOf(
      Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> outcome) {
    return outcome.fold(
        snapshot -> {
          throw new AssertionError(snapshot);
        },
        List::getFirst);
  }

  private static SubtitleRendition rendition(int trackNumber, String name) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.empty())
        .build();
  }
}
