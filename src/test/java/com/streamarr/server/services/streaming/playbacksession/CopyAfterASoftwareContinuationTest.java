package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.av1Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.h264Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevcNvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The hardware encoder of a burned-in subtitle's encode fails, a software encoder continues that
 * encode (ADR 0100), and the viewer turns the subtitle off. The copy that follows continues no
 * encode, and neither do its lower variants (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Copy After A Software Continuation Tests")
class CopyAfterASoftwareContinuationTest {

  private static final OptionalInt THE_IMAGE_TRACK = OptionalInt.of(0);
  private static final OptionalInt NO_SUBTITLE = OptionalInt.empty();

  // Each start that no call waits for.
  private final Queue<Runnable> formatAttempts = new ArrayDeque<>();
  private final LowerVariantPlayback server = new LowerVariantPlayback(formatAttempts::add);
  private final FakeTranscodeExecutor workers = server.getWorkers();
  private final PlaybackSessionService playback = server.getPlayback();
  private final SubtitleTrackSwitcher subtitles =
      new SubtitleTrackSwitcher(
          playback,
          new ReplacementSubtitleTracks(
              (_, _) -> StreamSessionSubtitles.none(), server.getMediaFiles()));
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  @BeforeEach
  void setUp() {
    workers.setTargetSoftwareEncoders(
        ExecutionTargetId.LOCAL,
        List.of(
            x265(EVERY_ENCODE_FEATURE),
            encoder("av1", "libsvtav1", EVERY_ENCODE_FEATURE),
            encoder("h264", "libx264", EVERY_ENCODE_FEATURE)));
  }

  // The refusal says nothing about the range that the copy plays, so no encode in another range
  // follows it.
  @Test
  @DisplayName(
      "Should end playback without an SDR encode when the only worker disconnects as the copy alone"
          + " starts")
  void shouldEndPlaybackWithoutAnSdrEncodeWhenTheOnlyWorkerDisconnectsAsTheCopyAloneStarts() {
    var copy = copyAfterTheSoftwareContinuationOf(anHdr10Source(), hevcNvenc());
    failALowerVariantOf(copy);

    workers.setHealthy(false);
    formatAttempts.remove().run();
    workers.setHealthy(true);
    runEveryFormatAttempt();

    var after = server.snapshotOf(copy, command);
    assertThat(after.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(
                        new PlaybackSessionFailure.CreationRejected(
                            new CreateStreamSessionRejection.TranscodeCapacityUnavailable())));
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(after.formatChange()).isEmpty();
  }

  // The failed encoder's codec family is AV1, so H.264 lower variants may use a hardware encoder.
  @ParameterizedTest(name = "{0}")
  @MethodSource("h264Encoders")
  @DisplayName(
      "Should list lower variants in the copy's codec family when the encode before the copy"
          + " continued in software in another codec family")
  void shouldListLowerVariantsInTheCopysFamilyWhenTheEncodeBeforeContinuedInAnotherFamily(
      WorkerVerifiedEncoder h264Encoder) {
    var copy = copyAfterTheSoftwareContinuationOf(anH264Source(), av1Nvenc(), h264Encoder);

    assertThat(sessionOf(copy).getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
    var lowerVariants = lowerVariantDecisionOf(copy);
    assertThat(lowerVariants.videoCodecFamily()).isEqualTo("h264");
    assertThat(lowerVariants.softwareEncoder()).isFalse();
  }

  static Stream<Named<WorkerVerifiedEncoder>> h264Encoders() {
    return Stream.of(
        Named.of("a hardware H.264 encoder", h264Nvenc()),
        Named.of("a software H.264 encoder", encoder("h264", "libx264", EVERY_ENCODE_FEATURE)));
  }

  // The worker still offers the hardware encoder, as after a refusal at its session limit.
  @Test
  @DisplayName(
      "Should list lower variants on software encoders when the encode before the copy continued in"
          + " software in the copy's codec family")
  void shouldListLowerVariantsOnSoftwareEncodersWhenTheEncodeBeforeContinuedInTheCopysFamily() {
    var copy = copyAfterTheSoftwareContinuationOf(anHdr10Source(), hevcNvenc());

    assertThat(sessionOf(copy).getVariants()).isNotEmpty();
    var lowerVariants = lowerVariantDecisionOf(copy);
    assertThat(lowerVariants.videoCodecFamily()).isEqualTo("hevc");
    assertThat(lowerVariants.softwareEncoder()).isTrue();
  }

  // ADR 0100 keeps the codec family off hardware encoders for the rest of the playback session, and
  // ADR 0086 puts a PQ encode first.
  @ParameterizedTest(name = "a lower variant failed before: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should encode in PQ on the software encoder when the viewer turns the burned-in subtitle on"
          + " again after the copy")
  void shouldEncodeInPqInSoftwareWhenTheViewerTurnsTheBurnedInSubtitleOnAgainAfterTheCopy(
      boolean aLowerVariantFailed) {
    var copy = copyAfterTheSoftwareContinuationOf(anHdr10Source(), hevcNvenc());
    if (aLowerVariantFailed) {
      failALowerVariantOf(copy);
      runEveryFormatAttempt();
    }

    var burnedIn = switchSubtitle(server.snapshotOf(copy, command), THE_IMAGE_TRACK);

    var encode = sessionOf(burnedIn);
    var decision = encode.getTranscodeDecision();
    assertThat(decision.burnedInSubtitle()).isPresent();
    assertThat(decision.videoCodecFamily()).isEqualTo("hevc");
    assertThat(decision.softwareEncoder()).isTrue();
    assertThat(encode.getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(burnedIn.formatAttemptCount()).isEqualTo(1);
    assertThat(burnedIn.formatChange()).isEmpty();
  }

  private PlaybackSessionSnapshot copyAfterTheSoftwareContinuationOf(
      MediaProbe source, WorkerVerifiedEncoder... encoders) {
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(encoders));
    server.getProbes().setDefaultProbe(source);
    var first = accepted(playback.start(command));
    var burnedIn = switchSubtitle(first, THE_IMAGE_TRACK);
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(
            sessionOf(burnedIn).getRegistration(), firstVariantOf(burnedIn)));
    runEveryFormatAttempt();

    var inSoftware = server.snapshotOf(burnedIn, command);
    assertThat(sessionOf(inSoftware).getTranscodeDecision().softwareEncoder()).isTrue();
    var copy = switchSubtitle(inSoftware, NO_SUBTITLE);
    assertThat(sessionOf(copy).getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    return copy;
  }

  private PlaybackSessionSnapshot switchSubtitle(
      PlaybackSessionSnapshot playing, OptionalInt position) {
    var switched =
        accepted(
            subtitles.switchSubtitleTrack(
                SwitchPlaybackSubtitleTrackCommand.builder()
                    .playbackSessionId(playing.playbackSessionId())
                    .streamSessionId(playing.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .position(Duration.ofSeconds(90))
                    .subtitleTrackPosition(position)
                    .build()));
    runEveryFormatAttempt();
    return switched;
  }

  private void failALowerVariantOf(PlaybackSessionSnapshot copy) {
    playback.onTerminalTranscodeFailure(
        terminalFailure(
            sessionOf(copy).getRegistration(), "720p", TranscodeFailure.OUTPUT_MISMATCH));
  }

  private void runEveryFormatAttempt() {
    while (!formatAttempts.isEmpty()) {
      formatAttempts.remove().run();
    }
  }

  private static String firstVariantOf(PlaybackSessionSnapshot encode) {
    return sessionOf(encode).getVariants().stream()
        .findFirst()
        .map(QualityVariant::label)
        .orElseGet(StreamSession::defaultVariant);
  }

  private static TranscodeDecision lowerVariantDecisionOf(PlaybackSessionSnapshot copy) {
    return sessionOf(copy).getTranscodeDecision().lowerVariantDecision().orElseThrow();
  }

  private static MediaProbe anHdr10Source() {
    return withAnImageTrack(hevc(CompatibleBase.PQ));
  }

  private static MediaProbe anH264Source() {
    return withAnImageTrack(defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build());
  }

  private static MediaProbe withAnImageTrack(MediaProbe source) {
    var videoAndAudio = ProbeFixture.completeProbe(source).streams();
    var imageTrack = subtitleTrack("hdmv_pgs_subtitle").index(videoAndAudio.size()).build();
    return source.toBuilder()
        .streams(Stream.concat(videoAndAudio.stream(), Stream.of(imageTrack)).toList())
        .build();
  }
}
