package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What the playback session starts, and what it learns, after a worker reports that an encoded
 * lower variant beside a copy failed (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Lower Variant Failure Tests")
class LowerVariantFailureTest {

  private static final String LOWER_VARIANT = "480p";
  private static final int FRENCH_AUDIO = 1;
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final MediaProbe PROBE =
      defaultProbeBuilder()
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("ac3").index(2).language(Optional.of("fre")).build()))
          .build();

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final List<CreateStreamSessionCommand> commands = new ArrayList<>();
  private final StartPlaybackSessionCommand start = startPlaybackBuilder().build();
  // What a subscriber reads at each change that the server announces.
  private final List<PlaybackSessionSnapshot> observed = new ArrayList<>();
  private final PlaybackSessionService playback = playbackOn(Runnable::run);
  private boolean copiesTheSource = true;

  @BeforeEach
  void setUp() {
    streams.shapeSessionsByCommand((command, session) -> {
      commands.add(command);
      var audio = command.audioTrackPosition().orElse(0);
      var decided = decidedFor(command);
      return session
          .mediaProbe(PROBE.withSessionAudioTrackAt(audio))
          .transcodeDecision(
              decided.getTranscodeDecision().toBuilder()
                  .audioDelivery(renditionsPlaying(audio))
                  .build())
          .variants(decided.getVariants());
    });
  }

  // Each start that no call waits for runs on the executor.
  private PlaybackSessionService playbackOn(Executor formatAttempts) {
    var service = new AtomicReference<PlaybackSessionService>();
    var subscription =
        PlaybackSessionRequest.builder()
            .playbackSessionId(start.playbackSessionId())
            .identity(start.identity())
            .build();
    service.set(
        playbackServiceBuilder(streams)
            .executor(formatAttempts)
            .eventPublisher(_ -> service.get().observe(subscription).ifPresent(observed::add))
            .maximumFormatAttempts(4)
            .build());
    return service.get();
  }

  // Auto copies the source beside H.264 lower variants, unless the command rules them or the copy
  // out.
  private StreamSession decidedFor(CreateStreamSessionCommand command) {
    if (!copiesTheSource || command.videoFormatConstraint() == VideoFormatConstraint.ENCODE_ONLY) {
      return defaultLadderSessionBuilder().build();
    }

    return command.withoutLowerVariants()
        ? defaultSessionBuilder().build()
        : copyLadderSessionBuilder().build();
  }

  // The stream session plays one of the two audio tracks and lists the other as a replacement, so a
  // switch to it needs a stream session of its own (ADR 0043).
  private static SessionAudioDelivery renditionsPlaying(int audioTrackPosition) {
    var played = audioTrackPosition + 1;
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(played)
        .renditions(List.of(new AudioRendition(played, remuxDecision().audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(3 - played))
        .build();
  }

  @Test
  @DisplayName(
      "Should start the copy alone on the playback choice and what the copy may do when a lower"
          + " variant fails for good")
  void shouldStartTheCopyAloneOnThePlaybackChoiceWhenALowerVariantFailsForGood() {
    var first = accepted(playback.start(start));

    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));

    var after = snapshotOf(first);
    assertThat(commands)
        .last()
        .satisfies(copyAlone -> {
          assertThat(copyAlone.withoutLowerVariants()).isTrue();
          assertThat(copyAlone.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(copyAlone.softwareContinuation()).isEmpty();
          assertThat(copyAlone.options().quality()).isEqualTo(VideoQuality.AUTO);
          assertThat(copyAlone.excludedEncodeCodecFamilies()).isEmpty();
          assertThat(copyAlone.excludedEncodeFormats()).isEmpty();
          assertThat(copyAlone.excludedHardwareEncodeCodecFamilies()).isEmpty();
        });
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(after.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .isEqualTo(List.of(DecisionReason.LOWER_VARIANT_FAILED));
    assertThat(streams.getAllSessions()).containsExactly(sessionOf(after));
  }

  // ADR 0086: every worker encodes the codec family of a failed hardware encoder only in software
  // for the rest of the playback session. No software encoder continues the lower variant itself.
  @Test
  @DisplayName(
      "Should start the copy alone and hold the codec family to software encoders when the hardware"
          + " encoder of a lower variant fails")
  void shouldHoldTheCodecFamilyToSoftwareWhenALowerVariantsHardwareEncoderFails() {
    var first = accepted(playback.start(start));

    playback.onRequestedVariantHardwareEncoderFailed(failedHardwareEncoderIn(sessionOf(first)));

    assertThat(commands)
        .last()
        .satisfies(copyAlone -> {
          assertThat(copyAlone.withoutLowerVariants()).isTrue();
          assertThat(copyAlone.softwareContinuation()).isEmpty();
          assertThat(copyAlone.excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
        });
    assertThat(snapshotOf(first).formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should start the copy alone without spending a format attempt when a lower variant's recovery"
          + " is exhausted")
  void shouldStartTheCopyAloneWhenALowerVariantsRecoveryIsExhausted() {
    var first = accepted(playback.start(start));

    playback.onVariantRecoveryExhausted(exhaustedRecoveryOf(LOWER_VARIANT, sessionOf(first)));

    assertThat(commands)
        .extracting(CreateStreamSessionCommand::withoutLowerVariants)
        .containsExactly(false, true);
    assertThat(snapshotOf(first).formatAttemptCount()).isEqualTo(1);
  }

  // The copy's own exhausted recovery ends the request as before (ADR 0044).
  @Test
  @DisplayName(
      "Should keep the stream session when the copy's own recovery is exhausted beside lower"
          + " variants")
  void shouldKeepTheStreamSessionWhenTheCopysOwnRecoveryIsExhaustedBesideLowerVariants() {
    var first = accepted(playback.start(start));

    playback.onVariantRecoveryExhausted(
        exhaustedRecoveryOf(StreamSession.defaultVariant(), sessionOf(first)));

    assertThat(snapshotOf(first)).isEqualTo(first);
    assertThat(commands).hasSize(1);
  }

  // The copy alone spends no format attempt, so a playback session that has none left still gets
  // it instead of failing.
  @Test
  @DisplayName(
      "Should start the copy alone when a lower variant fails and no format attempt is left")
  void shouldStartTheCopyAloneWhenALowerVariantFailsAndNoFormatAttemptIsLeft() {
    var lastAttempt = playbackServiceBuilder(streams).maximumFormatAttempts(1).build();
    var first = accepted(lastAttempt.start(start));

    lastAttempt.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));

    var after = lastAttempt.access(playbackRequest(first, start)).orElseThrow();
    assertThat(sessionOf(after)).isNotEqualTo(sessionOf(first));
    assertThat(sessionOf(after).getVariants()).isEmpty();
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  // The copy's own failure moves Auto to an encode in a format attempt that counts (ADR 0052).
  @Test
  @DisplayName(
      "Should encode and spend a format attempt when the copy itself fails beside lower variants")
  void shouldEncodeAndSpendAFormatAttemptWhenTheCopyItselfFailsBesideLowerVariants() {
    var first = accepted(playback.start(start));

    playback.onVideoCopyOutputMismatch(copyMismatchIn(sessionOf(first)));

    assertThat(commands)
        .last()
        .satisfies(encode -> {
          assertThat(encode.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(encode.withoutLowerVariants()).isFalse();
        });
    assertThat(snapshotOf(first).formatAttemptCount()).isEqualTo(2);
  }

  // Before the player's first media request, the server knows no played variant. The player starts
  // on the first-listed variant, which is the copy.
  @Test
  @DisplayName(
      "Should encode and spend a format attempt when the player reports a format failure before it"
          + " requested a media segment")
  void shouldEncodeAndSpendAFormatAttemptWhenThePlayerFailsBeforeItRequestedAMediaSegment() {
    var first = accepted(playback.start(start));

    var after = reportAFormatFailureOn(first);

    assertThat(commands.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(after.formatAttemptCount()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should keep the stream session when the player reports a format failure on a lower variant"
          + " after the copy ended normally")
  void shouldKeepTheNormalEndWhenThePlayerFailsOnALowerVariantAfterTheCopyEndedNormally() {
    var first = accepted(playback.start(start));
    sessionOf(first).tryMarkShortCopy(new ShortCopy(3, Duration.ofSeconds(24), true));
    streams.playVariant(sessionOf(first), LOWER_VARIANT);

    var after = reportAFormatFailureOn(first);

    assertThat(after.currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(sessionOf(first)));
    assertThat(commands).hasSize(1);
  }

  // Once a track switch replaced the stream session, the server no longer knows which variant
  // played, and the report names none.
  @Test
  @DisplayName(
      "Should count the player's format failure as the copy's and encode later when it arrives after"
          + " a track switch")
  void shouldCountThePlayersFormatFailureAsTheCopysWhenItArrivesAfterATrackSwitch() {
    var first = accepted(playback.start(start));
    streams.playVariant(sessionOf(first), LOWER_VARIANT);
    var switched = accepted(playback.switchAudioTrack(switchOf(first, FRENCH_AUDIO)));

    var afterTheFailure = reportAFormatFailureOn(first);
    accepted(playback.switchAudioTrack(switchOf(switched, 0)));

    assertThat(afterTheFailure).isEqualTo(switched);
    assertThat(commands.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  // The copy alone fails as any copy does.
  @Test
  @DisplayName(
      "Should encode and spend a format attempt when the copy alone fails after a lower variant")
  void shouldEncodeAndSpendAFormatAttemptWhenTheCopyAloneFailsAfterALowerVariant() {
    var first = accepted(playback.start(start));
    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));
    var copyAlone = snapshotOf(first);

    playback.onVideoCopyOutputMismatch(copyMismatchIn(sessionOf(copyAlone)));

    var after = snapshotOf(first);
    assertThat(commands.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(after.formatAttemptCount()).isEqualTo(2);
    assertThat(after.decisions().getLast().reasons()).first().isEqualTo(DecisionReason.COPY_FAILED);
  }

  // ADR 0052: a copy's normal end wins over every failure in its stream session.
  @Test
  @DisplayName(
      "Should keep the stream session when a lower variant fails after the copy ended normally")
  void shouldKeepTheStreamSessionWhenALowerVariantFailsAfterTheCopyEndedNormally() {
    var first = accepted(playback.start(start));
    sessionOf(first).tryMarkShortCopy(new ShortCopy(3, Duration.ofSeconds(24), true));

    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));

    var after = snapshotOf(first);
    assertThat(after.currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(sessionOf(first)));
    assertThat(commands).hasSize(1);
  }

  // A track switch replaced the stream session before the report. The lower variant's failure
  // teaches nothing about the copy, so the playback session still copies on the next switch.
  @Test
  @DisplayName(
      "Should change nothing and still copy later when a lower variant's failure arrives after a"
          + " track switch replaced its stream session")
  void shouldStillCopyLaterWhenALowerVariantsFailureArrivesAfterATrackSwitch() {
    var first = accepted(playback.start(start));
    var switched = accepted(playback.switchAudioTrack(switchOf(first, FRENCH_AUDIO)));

    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));
    var afterTheFailure = snapshotOf(first);
    accepted(playback.switchAudioTrack(switchOf(switched, 0)));

    assertThat(afterTheFailure).isEqualTo(switched);
    assertThat(commands)
        .hasSize(3)
        .last()
        .satisfies(later -> {
          assertThat(later.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(later.withoutLowerVariants()).isFalse();
        });
  }

  // The lower variant would fail again with the next track.
  @Test
  @DisplayName(
      "Should keep the copy alone when the viewer switches the audio track after a lower variant"
          + " failed")
  void shouldKeepTheCopyAloneWhenTheViewerSwitchesTheAudioTrackAfterALowerVariantFailed() {
    var first = accepted(playback.start(start));
    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));

    var french = accepted(playback.switchAudioTrack(switchOf(snapshotOf(first), FRENCH_AUDIO)));
    var english = accepted(playback.switchAudioTrack(switchOf(french, 0)));

    assertThat(commands)
        .extracting(CreateStreamSessionCommand::withoutLowerVariants)
        .containsExactly(false, true, true, true);
    assertThat(sessionOf(english).getVariants()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should return to the copy alone when a track switch fails to start after a lower variant"
          + " failed")
  void shouldReturnToTheCopyAloneWhenATrackSwitchFailsAfterALowerVariantFailed() {
    var first = accepted(playback.start(start));
    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));
    var french = accepted(playback.switchAudioTrack(switchOf(snapshotOf(first), FRENCH_AUDIO)));

    playback.onVideoCopyOutputMismatch(copyMismatchIn(sessionOf(french)));

    assertThat(commands.getLast())
        .satisfies(earlierTrack -> {
          assertThat(earlierTrack.audioTrackPosition()).isEmpty();
          assertThat(earlierTrack.withoutLowerVariants()).isTrue();
        });
  }

  @Test
  @DisplayName(
      "Should keep the copy alone when a copied stream holds no samples after a lower variant"
          + " failed")
  void shouldKeepTheCopyAloneWhenACopiedStreamHoldsNoSamplesAfterALowerVariantFailed() {
    var first = accepted(playback.start(start));
    playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));

    playback.onCopiedStreamsWithoutSamples(
        copiedStreamWithoutSamplesIn(StreamSession.defaultVariant(), sessionOf(snapshotOf(first))));

    assertThat(commands.getLast().streamsEndingEarly()).containsExactly(1);
    assertThat(commands.getLast().withoutLowerVariants()).isTrue();
    assertThat(snapshotOf(first).formatAttemptCount()).isEqualTo(2);
  }

  // The switch's stream session replaces the failed one once it starts, so the failure waits. A
  // refused switch leaves the failed one playing, so the copy alone replaces it then.
  @Test
  @DisplayName(
      "Should start the copy alone after the switch is refused when a lower variant fails while a"
          + " track switch starts beside it")
  void shouldStartTheCopyAloneAfterARefusedSwitchWhenALowerVariantFailsBesideTheSwitch() {
    var first = accepted(playback.start(start));
    var toFrench = switchOf(first, FRENCH_AUDIO);
    streams.whileNextSessionStarts(() -> {
      playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, sessionOf(first)));
      throw new IllegalStateException("The worker connection dropped");
    });

    assertThatThrownBy(() -> playback.switchAudioTrack(toFrench))
        .isInstanceOf(IllegalStateException.class);

    assertThat(commands)
        .extracting(CreateStreamSessionCommand::withoutLowerVariants)
        .containsExactly(false, false, true);
    assertThat(sessionOf(snapshotOf(first)).getVariants()).isEmpty();
  }

  // A worker can report the failure while the server still creates the stream session, for example
  // when the upload budget leaves the copy out and starts a lower variant.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should start the copy alone at the start position when a lower variant fails before the"
          + " stream session is ready")
  void shouldStartTheCopyAloneWhenALowerVariantFailsBeforeTheStreamSessionIsReady(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    streams.whileNextSessionStarts(() -> failure.accept(playback, startingSession()));
    var startLater =
        startPlaybackBuilder().startPosition(Optional.of(Duration.ofSeconds(600))).build();

    var first = accepted(playback.start(startLater));

    var after = playback.access(playbackRequest(first, startLater)).orElseThrow();
    assertThat(commands)
        .extracting(CreateStreamSessionCommand::withoutLowerVariants)
        .containsExactly(false, true);
    assertThat(commands.getLast().startPosition()).contains(Duration.ofSeconds(600));
    assertThat(streams.getAllSessions()).containsExactly(sessionOf(after));
    assertThat(sessionOf(after).getVariants()).isEmpty();
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(DecisionReason.LOWER_VARIANT_FAILED);
  }

  // The first stream session tells what the source offers, and a subscriber reads the playback
  // session again only at a change.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should show the source's choices at every change when a lower variant fails before the"
          + " stream session is ready")
  void shouldShowTheSourcesChoicesAtEveryChangeWhenALowerVariantFailsBeforeTheStreamSessionIsReady(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    streams.whileNextSessionStarts(() -> failure.accept(playback, startingSession()));

    var answer = accepted(playback.start(start));

    assertThat(answer.offeredChoices()).isNotEmpty();
    assertThat(observed)
        .isNotEmpty()
        .allSatisfy(
            change -> assertThat(change.offeredChoices()).isEqualTo(answer.offeredChoices()));
    assertThatTheLastChangeShowsTheCopyAlone();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should answer with the copy alone that still starts and announce it once it is ready when a"
          + " lower variant fails before the stream session is ready")
  void shouldAnswerWithTheCopyAloneThatStillStartsWhenALowerVariantFailsBeforeTheAnswer(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    var formatAttempts = new ArrayDeque<Runnable>();
    var queueing = playbackOn(formatAttempts::add);
    streams.whileNextSessionStarts(() -> failure.accept(queueing, startingSession()));

    var answer = accepted(queueing.start(start));
    var commandsAtTheAnswer = List.copyOf(commands);
    formatAttempts.remove().run();

    assertThat(answer.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(commandsAtTheAnswer).hasSize(1);
    assertThat(commands.getLast().registration())
        .isEqualTo(answer.currentFormatAttempt().registration());
    assertThatTheLastChangeShowsTheCopyAlone();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should announce the copy alone when a lower variant fails after the client got the answer"
          + " that names the stream session")
  void shouldAnnounceTheCopyAloneWhenALowerVariantFailsAfterTheClientGotItsAnswer(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    var answer = accepted(playback.start(start));
    observed.clear();

    failure.accept(playback, sessionOf(answer));

    assertThat(sessionOf(answer).getVariants()).isNotEmpty();
    assertThatTheLastChangeShowsTheCopyAlone();
  }

  private void assertThatTheLastChangeShowsTheCopyAlone() {
    assertThat(observed)
        .last()
        .satisfies(change -> {
          assertThat(sessionOf(change).getVariants()).isEmpty();
          assertThat(sessionOf(change).getTranscodeDecision().transcodeMode().copiesVideo())
              .isTrue();
          assertThat(change.formatAttemptCount()).isEqualTo(1);
        });
  }

  // The copy can still play the chosen track, so the failure does not fail the switch.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should complete the switch and play the chosen track in the copy alone when a lower variant"
          + " fails while the switch's stream session starts beside a copy")
  void shouldPlayTheChosenTrackInTheCopyAloneWhenALowerVariantFailsWhileASwitchStartsBesideACopy(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    var first = accepted(playback.start(start));
    streams.whileNextSessionStarts(() -> failure.accept(playback, startingSession()));

    var switched = playback.switchAudioTrack(switchOf(first, FRENCH_AUDIO));

    assertThat(switched).isInstanceOf(Outcome.Accepted.class);
    assertThatTheCopyAlonePlaysTheFrenchTrack(first);
  }

  // An encode ends before the switch's stream session starts, so nothing plays meanwhile.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfALowerVariant")
  @DisplayName(
      "Should complete the switch and play the chosen track in the copy alone when a lower variant"
          + " fails while the switch's stream session starts after an encode")
  void shouldPlayTheChosenTrackInTheCopyAloneWhenALowerVariantFailsWhileASwitchStartsAfterAnEncode(
      BiConsumer<PlaybackSessionService, StreamSession> failure) {
    copiesTheSource = false;
    var first = accepted(playback.start(start));
    copiesTheSource = true;
    streams.whileNextSessionStarts(() -> failure.accept(playback, startingSession()));

    var switched = playback.switchAudioTrack(switchOf(first, FRENCH_AUDIO));

    assertThat(switched).isInstanceOf(Outcome.Accepted.class);
    assertThatTheCopyAlonePlaysTheFrenchTrack(first);
  }

  private void assertThatTheCopyAlonePlaysTheFrenchTrack(PlaybackSessionSnapshot first) {
    var after = snapshotOf(first);
    assertThat(commands)
        .extracting(CreateStreamSessionCommand::withoutLowerVariants)
        .containsExactly(false, false, true);
    assertThat(commands.getLast().audioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(streams.getAllSessions()).containsExactly(sessionOf(after));
    assertThat(sessionOf(after).getVariants()).isEmpty();
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(DecisionReason.LOWER_VARIANT_FAILED);
  }

  // The switch's stream session cannot play once its copy failed, whatever its lower variant did.
  @Test
  @DisplayName(
      "Should fail the switch and keep what plays when the copy fails after a lower variant while"
          + " the switch's stream session starts")
  void shouldFailTheSwitchWhenTheCopyFailsAfterALowerVariantWhileTheSwitchStarts() {
    var first = accepted(playback.start(start));
    streams.whileNextSessionStarts(() -> {
      playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, startingSession()));
      playback.onVideoCopyOutputMismatch(copyMismatchIn(startingSession()));
    });

    var switched = playback.switchAudioTrack(switchOf(first, FRENCH_AUDIO));

    assertThat(switched)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(snapshotOf(first).currentFormatAttempt()).isEqualTo(first.currentFormatAttempt());
    assertThat(streams.getAllSessions()).containsExactly(sessionOf(first));
  }

  private static Stream<Named<BiConsumer<PlaybackSessionService, StreamSession>>>
      failuresOfALowerVariant() {
    return Stream.of(
        Named.of(
            "a terminal failure",
            (playback, session) ->
                playback.onTerminalTranscodeFailure(terminalFailureOf(LOWER_VARIANT, session))),
        Named.of(
            "a failed hardware encoder",
            (playback, session) ->
                playback.onRequestedVariantHardwareEncoderFailed(failedHardwareEncoderIn(session))),
        Named.of(
            "an exhausted recovery",
            (playback, session) ->
                playback.onVariantRecoveryExhausted(exhaustedRecoveryOf(LOWER_VARIANT, session))));
  }

  // The stream session that the server creates now.
  private StreamSession startingSession() {
    return streams.findSession(commands.getLast().registration()).orElseThrow();
  }

  // Every job attempt that copies the stream finds the same thing, so it says as much about the
  // copy as about the lower variant that reported it (ADR 0094).
  @Test
  @DisplayName(
      "Should spend a format attempt and end the stream early when a lower variant's job finds a"
          + " copied stream without samples")
  void shouldSpendAFormatAttemptWhenALowerVariantsJobFindsACopiedStreamWithoutSamples() {
    var first = accepted(playback.start(start));

    playback.onCopiedStreamsWithoutSamples(
        copiedStreamWithoutSamplesIn(LOWER_VARIANT, sessionOf(first)));

    assertThat(commands.getLast().streamsEndingEarly()).containsExactly(1);
    assertThat(commands.getLast().withoutLowerVariants()).isFalse();
    assertThat(snapshotOf(first).formatAttemptCount()).isEqualTo(2);
  }

  private PlaybackSessionSnapshot reportAFormatFailureOn(PlaybackSessionSnapshot playing) {
    return playback
        .reportFormatFailure(
            ReportPlaybackFormatFailureCommand.builder()
                .playbackSessionId(playing.playbackSessionId())
                .streamSessionId(playing.currentFormatAttempt().streamSessionId())
                .identity(start.identity())
                .reason(PlaybackFormatFailure.DECODE_ERROR)
                .build())
        .orElseThrow();
  }

  private PlaybackSessionSnapshot snapshotOf(PlaybackSessionSnapshot earlier) {
    return playback.access(playbackRequest(earlier, start)).orElseThrow();
  }

  private SwitchPlaybackAudioTrackCommand switchOf(
      PlaybackSessionSnapshot playing, int audioTrackPosition) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playing.playbackSessionId())
        .streamSessionId(playing.currentFormatAttempt().streamSessionId())
        .identity(start.identity())
        .audioTrackPosition(audioTrackPosition)
        .position(VIEWER_POSITION)
        .build();
  }

  private static TerminalTranscodeFailureEvent terminalFailureOf(
      String variantLabel, StreamSession session) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(variantLabel)
        .failure(TranscodeFailure.INVALID_SPECIFICATION)
        .build();
  }

  private static RequestedVariantHardwareEncoderFailedEvent failedHardwareEncoderIn(
      StreamSession session) {
    return RequestedVariantHardwareEncoderFailedEvent.builder()
        .registration(session.getRegistration())
        .variantLabel(LOWER_VARIANT)
        .build();
  }

  private static VariantRecoveryExhaustedEvent exhaustedRecoveryOf(
      String variantLabel, StreamSession session) {
    return VariantRecoveryExhaustedEvent.builder()
        .registration(session.getRegistration())
        .variantLabel(variantLabel)
        .build();
  }

  private static CopiedStreamsWithoutSamplesEvent copiedStreamWithoutSamplesIn(
      String variantLabel, StreamSession session) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(variantLabel)
        .streamIndexes(Set.of(1))
        .build();
  }

  private static VideoCopyOutputMismatchEvent copyMismatchIn(StreamSession session) {
    return new VideoCopyOutputMismatchEvent(
        session.getRegistration(), UUID.randomUUID(), StreamSession.defaultVariant());
  }

  private static StreamSession sessionOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
