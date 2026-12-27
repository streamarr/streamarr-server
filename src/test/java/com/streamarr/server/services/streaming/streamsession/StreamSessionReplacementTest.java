package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playbacksession.AudioTrackSwitchRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackAudioTrackCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchedTrack;
import java.time.Duration;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Replacement Tests")
class StreamSessionReplacementTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final StreamSessionService service = rig.service();
  private final SegmentDeliveryCoordinator coordinator = rig.coordinator();

  @Test
  @DisplayName("Should encode a new child when the copied format mismatches")
  void shouldEncodeANewChildWhenTheCopiedFormatMismatches() {
    var playback = logicalPlayback();
    var command = logicalStart().build();
    var initial = accepted(playback.start(command));
    var oldId = initial.currentFormatAttempt().streamSessionId();

    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            runtimeRegistry.registrationOf(oldId), UUID.randomUUID(), "default"));

    var recovered =
        playback
            .access(
                PlaybackSessionRequest.builder()
                    .playbackSessionId(initial.playbackSessionId())
                    .identity(command.identity())
                    .build())
            .orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.streamSessionId()).isNotEqualTo(oldId);
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(ready.session().getTranscodeDecision().videoCodecFamily())
                  .isEqualTo("h264");
              assertThat(service.getAllSessions()).containsExactly(ready.session());
            });
  }

  // ADR 0052: a fixed quality's failed copy falls back to the fixed quality's own encode, which is
  // one variant (ADR 0050).
  @Test
  @DisplayName("Should encode one variant at the fixed quality when the fixed quality's copy fails")
  void shouldEncodeOneVariantAtTheFixedQualityWhenTheFixedQualitysCopyFails() {
    var playback = logicalPlayback();
    var command =
        logicalStart()
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .build();
    var initial = accepted(playback.start(command));
    assertThat(initial.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isTrue());

    var recovered =
        playback
            .reportFormatFailure(
                ReportPlaybackFormatFailureCommand.builder()
                    .playbackSessionId(initial.playbackSessionId())
                    .streamSessionId(initial.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .reason(PlaybackFormatFailure.DECODE_ERROR)
                    .build())
            .orElseThrow();

    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.FULL_HD_1080P);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(ready.session().getVariants())
                  .extracting(QualityVariant::width, QualityVariant::height)
                  .containsExactly(tuple(1920, 1080));
              assertThat(service.getAllSessions()).containsExactly(ready.session());
            });
  }

  @Test
  @DisplayName("Should exclude a failed encoded family when the client reports a format failure")
  void shouldExcludeAFailedEncodedFamilyWhenTheClientReportsAFormatFailure() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    var playback = logicalPlayback();
    var command = logicalStart().capabilityDeclaration(av1AndH264Declaration()).build();
    var initial = accepted(playback.start(command));
    assertThat(initial.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().videoCodecFamily())
                    .isEqualTo("h264"));

    var recovered =
        playback
            .reportFormatFailure(
                ReportPlaybackFormatFailureCommand.builder()
                    .playbackSessionId(initial.playbackSessionId())
                    .streamSessionId(initial.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .reason(PlaybackFormatFailure.DECODE_ERROR)
                    .build())
            .orElseThrow();

    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().videoCodecFamily())
                    .isEqualTo("av1"));
  }

  // ADR 0045: a player that cannot select an audio track direct-plays the file's first track, and
  // the viewer's switch to another track moves it to HLS, which plays the chosen track.
  @Test
  @DisplayName(
      "Should play the chosen audio track over HLS when the viewer switches tracks during direct"
          + " play")
  void shouldPlayTheChosenAudioTrackOverHlsWhenTheViewerSwitchesTracksDuringDirectPlay() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var playback = logicalPlayback();
    var command =
        logicalStart()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .capabilityDeclaration(
                directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build())
            .build();
    var directPlay = accepted(playback.start(command));
    assertThat(directPlay.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY));

    var switched =
        accepted(
            playback.switchAudioTrack(
                SwitchPlaybackAudioTrackCommand.builder()
                    .playbackSessionId(directPlay.playbackSessionId())
                    .streamSessionId(directPlay.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .audioTrackPosition(1)
                    .position(Duration.ZERO)
                    .build()));

    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.HLS);
              assertThat(ready.session().getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
              assertThat(service.getAllSessions()).containsExactly(ready.session());
            });
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().audioStreamIndex())
        .isEqualTo(OptionalInt.of(2));
  }

  // ADR 0045: direct play needs no connected worker, so a switch that HLS cannot serve leaves the
  // viewer on the track that direct play plays.
  @Test
  @DisplayName("Should keep direct play when the viewer switches tracks and no worker is connected")
  void shouldKeepDirectPlayWhenTheViewerSwitchesTracksAndNoWorkerIsConnected() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    transcodeExecutor.setHealthy(false);
    var playback = logicalPlayback();
    var command =
        logicalStart()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .capabilityDeclaration(
                directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build())
            .build();
    var directPlay = accepted(playback.start(command));

    var outcome =
        playback.switchAudioTrack(
            SwitchPlaybackAudioTrackCommand.builder()
                .playbackSessionId(directPlay.playbackSessionId())
                .streamSessionId(directPlay.currentFormatAttempt().streamSessionId())
                .identity(command.identity())
                .audioTrackPosition(1)
                .position(Duration.ZERO)
                .build());

    assertThat(outcome)
        .isInstanceOfSatisfying(
            Outcome.Rejected.class,
            rejected ->
                assertThat(rejected.rejections())
                    .singleElement()
                    .isInstanceOf(AudioTrackSwitchRejection.StreamSessionRefused.class));
    assertThat(
            playback.access(
                PlaybackSessionRequest.builder()
                    .playbackSessionId(directPlay.playbackSessionId())
                    .identity(command.identity())
                    .build()))
        .contains(directPlay);
    assertThat(service.getAllSessions())
        .singleElement()
        .extracting(StreamSession::getDelivery)
        .isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  // The player waits on the first segment of the switch's HLS stream session, which the worker
  // fails. That request ends, so the client's status check reads the playback session (ADR 0106).
  @Test
  @DisplayName(
      "Should end the held segment request and name the audio control when the worker fails the"
          + " HLS stream session of an audio switch before its first media segment")
  void shouldEndTheHeldRequestAndNameTheAudioControlWhenTheWorkerFailsTheAudioSwitchsSession()
      throws Exception {
    var failed = failTheAudioSwitchWhileASegmentRequestWaits();

    failed.playback().onTerminalTranscodeFailure(invalidSpecificationOf(failed.switched()));

    assertThat(failed.ended()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThatTheEarlierAudioTrackPlaysWithTheFailureNamed(
        failed, failed.playback().access(failed.status()).orElseThrow());
  }

  // The worker wakes the held request before the playback session hears of the failure, so the
  // client's status read can still find the failed stream session and report it (ADR 0052).
  @Test
  @DisplayName(
      "Should name the audio control in the answer to the client's report when the client reads"
          + " the playback session before it hears of the worker's failure")
  void shouldNameTheAudioControlWhenTheClientReportsTheFailedSwitchBeforeTheFailureArrives()
      throws Exception {
    var failed = failTheAudioSwitchWhileASegmentRequestWaits();
    var playback = failed.playback();
    var read = playback.access(failed.status()).orElseThrow();

    var reported =
        playback
            .reportFormatFailure(
                ReportPlaybackFormatFailureCommand.builder()
                    .playbackSessionId(failed.status().playbackSessionId())
                    .streamSessionId(read.currentFormatAttempt().streamSessionId())
                    .identity(failed.status().identity())
                    .reason(PlaybackFormatFailure.DECODE_ERROR)
                    .build())
            .orElseThrow();
    playback.onTerminalTranscodeFailure(invalidSpecificationOf(failed.switched()));

    assertThat(read.currentFormatAttempt().streamSessionId()).isEqualTo(failed.switchedId());
    assertThatTheEarlierAudioTrackPlaysWithTheFailureNamed(failed, reported);
    var following = playback.access(failed.status()).orElseThrow();
    assertThat(following.currentFormatAttempt().streamSessionId())
        .isEqualTo(reported.currentFormatAttempt().streamSessionId());
    assertThat(following.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(service.getAllSessions())
        .singleElement()
        .extracting(StreamSession::getStreamSessionId)
        .isEqualTo(reported.currentFormatAttempt().streamSessionId());
  }

  // Direct play switches to the second audio track, and the worker fails that switch's HLS stream
  // session while the player waits on its first segment.
  private FailedAudioSwitch failTheAudioSwitchWhileASegmentRequestWaits() throws Exception {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var playback = logicalPlayback();
    var command =
        logicalStart()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .capabilityDeclaration(
                directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build())
            .build();
    var directPlay = accepted(playback.start(command));
    var switchedId =
        accepted(
                playback.switchAudioTrack(
                    SwitchPlaybackAudioTrackCommand.builder()
                        .playbackSessionId(directPlay.playbackSessionId())
                        .streamSessionId(directPlay.currentFormatAttempt().streamSessionId())
                        .identity(command.identity())
                        .audioTrackPosition(1)
                        .position(Duration.ZERO)
                        .build()))
            .currentFormatAttempt()
            .streamSessionId();
    var switched = runtimeRegistry.registrationOf(switchedId);
    var variant = StreamSession.defaultVariant();
    var looks = transcodeExecutor.livenessChecks(switchedId, variant);
    var held =
        CompletableFuture.supplyAsync(() -> coordinator.deliver(switched, variant, "segment0.m4s"));
    transcodeExecutor.awaitLivenessCheckCount(switchedId, variant, looks + 1);

    transcodeExecutor.failTerminally(switched, TranscodeFailure.INVALID_SPECIFICATION);
    return FailedAudioSwitch.builder()
        .playback(playback)
        .status(
            PlaybackSessionRequest.builder()
                .playbackSessionId(directPlay.playbackSessionId())
                .identity(command.identity())
                .build())
        .switched(switched)
        .ended(held.get(2, TimeUnit.SECONDS))
        .build();
  }

  @Builder
  private record FailedAudioSwitch(
      PlaybackSessionService playback,
      PlaybackSessionRequest status,
      StreamSessionRegistration switched,
      SegmentDelivery ended) {

    UUID switchedId() {
      return switched.streamSessionId();
    }
  }

  private static void assertThatTheEarlierAudioTrackPlaysWithTheFailureNamed(
      FailedAudioSwitch failed, PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getStreamSessionId()).isNotEqualTo(failed.switchedId());
              assertThat(ready.session().getMediaProbe().sessionAudioTrackPosition()).hasValue(0);
            });
  }

  private static TerminalTranscodeFailureEvent invalidSpecificationOf(
      StreamSessionRegistration registration) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(StreamSession.defaultVariant())
        .failure(TranscodeFailure.INVALID_SPECIFICATION)
        .build();
  }

  private PlaybackSessionService logicalPlayback() {
    return rig.logicalPlayback();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return rig.logicalStart();
  }
}
