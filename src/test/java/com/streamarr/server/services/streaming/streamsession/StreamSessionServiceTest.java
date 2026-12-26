package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.ProbeFixture.hevcMain10Probe;
import static com.streamarr.server.fixtures.ProbeFixture.keyframesAtMillis;
import static com.streamarr.server.fixtures.ProbeFixture.probeWithAudioEnd;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlayCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.newStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.FakeLearnedStreamEndRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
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
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Service Tests")
class StreamSessionServiceTest {

  private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
  private StreamSessionServiceRig rig =
      StreamSessionServiceRig.builder().sessionMutex(sessionMutex).build();
  private final FakeMediaFileRepository mediaFileRepository = rig.mediaFiles();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeLearnedStreamEndRepository learnedStreamEnds = rig.learnedStreamEnds();
  private final FakePlaybackAuthorityGate authorityGate = rig.authorityGate();
  private final SimpleMeterRegistry meters = rig.meters();
  private FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private StreamSessionService service = rig.service();
  private SegmentDeliveryCoordinator coordinator = rig.coordinator();
  private ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private JobAttemptPauser jobAttemptPauser = rig.jobAttemptPauser();
  private ServerUploadBudget uploadBudget = rig.uploadBudget();

  @Test
  @DisplayName("Should reject session creation when the media file has no persisted probe outcome")
  void shouldRejectSessionCreationWhenTheMediaFileHasNoPersistedProbeOutcome() {
    probeResults.clear();
    var file = seedMediaFile();
    var command = createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.ProbeNotReady()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @Nested
  @DisplayName("Start position")
  class StartPosition {

    @ParameterizedTest
    @MethodSource("viewerMaximumsThatLeaveNoPicture")
    @DisplayName("Should give no copied end when the replacement encode has no output picture")
    void shouldGiveNoCopiedEndWhenTheReplacementEncodeHasNoOutputPicture(StreamingOptions options) {
      var source = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build();
      probeResults.setDefaultProbe(source);
      var command =
          replacementAtTwelveSeconds()
              .options(options)
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .build();

      var end = service.copiedAudioEnd(command, source, Optional.empty());

      assertThat(end).isEmpty();
      assertThat(rejectionOf(service.createSession(command)))
          .isEqualTo(new CreateStreamSessionRejection.InvalidPictureSize());
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false, 12", "true, 13"})
    @DisplayName("Should preview the copied audio end without a job when the video grid changes")
    void shouldPreviewTheCopiedAudioEndWithoutAJobWhenTheVideoGridChanges(
        boolean withKeyframes, int endSeconds) {
      var source = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10)));
      if (!withKeyframes) {
        source.keyframes(new KeyframeKnowledge.NotReported());
        transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
      }

      var command = replacementAtTwelveSeconds().audioTrackPosition(OptionalInt.of(0)).build();

      var end = service.copiedAudioEnd(command, source.build(), Optional.empty());

      assertThat(end).contains(Duration.ofSeconds(endSeconds));
      assertThat(meters.find("streamarr.streaming.stream_copy_refusals").counters()).isEmpty();
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(transcodeExecutor.getStopped()).isEmpty();
      assertThat(service.getAllSessions()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should use the new stream's copy end when the earlier rendition is for another stream")
    void shouldUseTheNewStreamsCopyEndWhenTheEarlierRenditionIsForAnotherStream() {
      var source = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build();
      var command =
          replacementAtTwelveSeconds()
              .chosenRendition(Optional.of(new AudioRendition(2, AudioDecision.stereoAac())))
              .build();

      assertThat(service.copiedAudioEnd(command, source, Optional.empty()))
          .contains(Duration.ofSeconds(13));
    }

    private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder
        replacementAtTwelveSeconds() {
      return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
          .startPosition(Optional.of(Duration.ofSeconds(12)));
    }

    @Test
    @DisplayName("Should end the playlist at the audio boundary when copied audio has a known end")
    void shouldEndThePlaylistAtTheAudioBoundaryWhenCopiedAudioHasAKnownEnd() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build());

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .satisfies(request -> {
            assertThat(request.advertisedEnd()).contains(Duration.ofSeconds(13));
            assertThat(request.mediaSegmentCount()).isEqualTo(2);
          });
      assertThat(
              new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                  .generateMediaPlaylist(session, StreamSession.defaultVariant(), "token"))
          .contains("segment0.m4s", "segment1.m4s", "#EXT-X-ENDLIST")
          .doesNotContain("segment2.m4s");
    }

    @Test
    @DisplayName("Should preserve padded audio recovery when only a job learned the audio end")
    void shouldPreservePaddedAudioRecoveryWhenOnlyAJobLearnedTheAudioEnd() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.empty()).build());
      var file = seedMediaFile();
      var snapshot = probeResults.findByMediaFileId(file.getId()).orElseThrow().getSnapshot();
      assertThat(
              learnedStreamEnds.store(
                  LearnedStreamEnd.builder()
                      .mediaFileId(file.getId())
                      .snapshot(snapshot)
                      .streamIndex(1)
                      .endTime(Duration.ofSeconds(10))
                      .build()))
          .isTrue();

      var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getTranscodeDecision().audioDecision().mode())
          .isEqualTo(AudioMode.TRANSCODE);
      assertThat(session.getFixedMediaEnd()).isEmpty();
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .satisfies(
              request -> assertThat(request.advertisedEnd()).contains(Duration.ofSeconds(26)));
    }

    @Test
    @DisplayName(
        "Should keep the copied audio boundary when a format recovery changes the segment grid")
    void shouldKeepTheCopiedAudioBoundaryWhenAFormatRecoveryChangesTheSegmentGrid() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build());
      var playback = logicalPlayback();
      var command = logicalStart().build();
      var initial = accepted(playback.start(command));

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
              ready -> {
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isFalse();
                assertThat(ready.session().getTranscodeDecision().audioDecision().mode())
                    .isEqualTo(AudioMode.COPY);
                assertThat(ready.session().getMediaEnd()).isEqualTo(Duration.ofSeconds(13));
              });
      assertThat(transcodeExecutor.getStartedRequests())
          .hasSize(2)
          .allSatisfy(
              request -> assertThat(request.advertisedEnd()).contains(Duration.ofSeconds(13)));
    }

    @ParameterizedTest
    @CsvSource({"13, 1", "20, 1", "100, 1", "20, 0"})
    @DisplayName(
        "Should finish without starting a worker when resuming at or past the copied audio boundary")
    void shouldFinishWithoutStartingAWorkerWhenResumingAtOrPastTheCopiedAudioBoundary(
        long startSeconds, int availableSlots) {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build());
      transcodeExecutor.setAvailableSlots(availableSlots);
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofSeconds(startSeconds)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(13));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(service.getAllSessions()).containsExactly(session);
    }

    @ParameterizedTest
    @CsvSource({
      "6500, COPY_OR_ENCODE, 6500",
      "6501, COPY_OR_ENCODE, 13000",
      "13000, COPY_OR_ENCODE, 13000",
      "25000, COPY_OR_ENCODE, 26000",
      "10000, ENCODE_ONLY, 12000",
      "6000, ENCODE_ONLY, 6000",
      "6001, ENCODE_ONLY, 12000"
    })
    @DisplayName("Should keep the last audio sample in its segment when choosing the playback end")
    void shouldKeepTheLastAudioSampleInItsSegmentWhenChoosingThePlaybackEnd(
        long audioEndMillis, VideoFormatConstraint constraint, long expectedEndMillis) {
      probeResults.setDefaultProbe(
          probeWithAudioEnd(Optional.of(Duration.ofMillis(audioEndMillis))).build());
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .videoFormatConstraint(constraint)
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
      assertThat(session.getMediaEnd()).isEqualTo(Duration.ofMillis(expectedEndMillis));
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .satisfies(request ->
              assertThat(request.advertisedEnd()).contains(Duration.ofMillis(expectedEndMillis)));
    }

    @ParameterizedTest
    @CsvSource({"0, 13", "1, 26"})
    @DisplayName(
        "Should choose the media end from the selected audio track when tracks end at different times")
    void shouldChooseTheMediaEndFromTheSelectedAudioTrackWhenTracksEndAtDifferentTimes(
        int audioTrackPosition, long expectedEndSeconds) {
      var probe = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build();
      probeResults.setDefaultProbe(
          probe.toBuilder()
              .streams(
                  List.of(
                      probe.streams().getFirst(),
                      probe.audioStreams().getFirst(),
                      probe.audioStreams().getFirst().toBuilder()
                          .index(2)
                          .endTime(Optional.of(Duration.ofSeconds(20)))
                          .build()))
              .build());
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .audioTrackPosition(OptionalInt.of(audioTrackPosition))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(audioTrackPosition);
      assertThat(session.getMediaEnd()).isEqualTo(Duration.ofSeconds(expectedEndSeconds));
    }

    @Test
    @DisplayName(
        "Should finish without reserving capacity when an eligible encode resumes past the audio boundary")
    void shouldFinishWithoutReservingCapacityWhenAnEligibleEncodeResumesPastTheAudioBoundary() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build());
      transcodeExecutor.setAvailableSlots(0);
      transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .startPosition(Optional.of(Duration.ofSeconds(20)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(12));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    }

    // No stream states its end, so the session has no copied-audio boundary and its media ends at
    // the container's 26 s.
    @ParameterizedTest
    @CsvSource({"26, 1", "40, 1", "26, 0"})
    @DisplayName(
        "Should finish without starting a worker when resuming at or past the media end of a session"
            + " without a copied-audio boundary")
    void shouldFinishWithoutStartingAWorkerWhenResumingAtOrPastTheMediaEndWithoutABoundary(
        long startSeconds, int availableSlots) {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.empty()).build());
      transcodeExecutor.setAvailableSlots(availableSlots);
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofSeconds(startSeconds)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getFixedMediaEnd()).isEmpty();
      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(26));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(service.getAllSessions()).containsExactly(session);
    }

    @Test
    @DisplayName(
        "Should finish without reserving capacity when an eligible encode resumes past the media end")
    void shouldFinishWithoutReservingCapacityWhenAnEligibleEncodeResumesPastTheMediaEnd() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.empty()).build());
      transcodeExecutor.setAvailableSlots(0);
      transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .startPosition(Optional.of(Duration.ofSeconds(30)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(26));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    }

    @Test
    @DisplayName(
        "Should prefer AV1 using the original 10-bit offer when hardware returns during a start at or"
            + " past the media end")
    void
        shouldPreferAv1UsingTheOriginalTenBitOfferWhenHardwareReturnsDuringAStartAtOrPastTheMediaEnd() {
      var executor =
          new FakeTranscodeExecutor() {
            @Override
            public EncoderInventory encoders(EncoderInventory.Scope scope) {
              var offers = super.encoders(scope);
              if (scope == VERIFIED) {
                setTargetEncoders(ExecutionTargetId.LOCAL, List.of(av1Nvenc(), libx264()));
              }

              return offers;
            }
          };
      executor.setEncodableVideoCodecFamilies(Set.of("av1", "h264"));
      executor.limitJobSlots(ExecutionTargetId.LOCAL, 0);
      var tenBit = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT));
      executor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(tenBit, libx264()));
      probeResults.setDefaultProbe(
          hevcMain10Probe(
              new VideoDynamicRange(
                  CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .capabilityDeclaration(av1AndH264Declaration())
              .startPosition(Optional.of(Duration.ofDays(1)))
              .build();

      var session = accepted(serviceWith(executor, runtimeRegistry).createSession(command));

      assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
      assertThat(session.getTranscodeDecision().videoEncodeFormat())
          .isEqualTo(EncodeFormat.SDR_10_BIT);
      assertThat(executor.getStartedRequests()).isEmpty();
    }

    // Only a job attempt learned where the audio ends, so the session pads the audio up to the
    // media
    // end instead of ending at a copied-audio boundary.
    @Test
    @DisplayName(
        "Should finish a resume at the media end when the session pads audio whose end only a job"
            + " learned")
    void shouldFinishAResumeAtTheMediaEndWhenTheSessionPadsAudioWhoseEndOnlyAJobLearned() {
      probeResults.setDefaultProbe(probeWithAudioEnd(Optional.empty()).build());
      var file = seedMediaFile();
      var snapshot = probeResults.findByMediaFileId(file.getId()).orElseThrow().getSnapshot();
      assertThat(
              learnedStreamEnds.store(
                  LearnedStreamEnd.builder()
                      .mediaFileId(file.getId())
                      .snapshot(snapshot)
                      .streamIndex(1)
                      .endTime(Duration.ofSeconds(10))
                      .build()))
          .isTrue();
      var command =
          createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofSeconds(26)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getTranscodeDecision().audioDecision().mode())
          .isEqualTo(AudioMode.TRANSCODE);
      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(26));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // Workers refuse an encode without an output frame rate, so no such encode can finish a resume.
    @ParameterizedTest
    @ValueSource(longs = {10, 26, 40})
    @DisplayName(
        "Should refuse a resume as it refuses playback from the start when every encoder is busy and"
            + " the source has no frame rate")
    void shouldRefuseAResumeAsItRefusesPlaybackFromTheStartWhenEveryEncoderIsBusyWithoutAFrameRate(
        long startSeconds) {
      probeResults.setDefaultProbe(
          probeWithAudioEnd(Optional.empty()).framerate(OptionalDouble.empty()).build());
      transcodeExecutor.setAvailableSlots(0);
      transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
      var file = seedMediaFile();
      var fromTheStart =
          createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .build();
      var refusalFromTheStart = rejectionOf(service.createSession(fromTheStart));
      var resume =
          createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .startPosition(Optional.of(Duration.ofSeconds(startSeconds)))
              .build();

      var outcome = service.createSession(resume);

      assertThat(rejectionOf(outcome)).isEqualTo(refusalFromTheStart);
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // A copy's segment opens at its keyframe, so a position before the keyframe that opens segment
    // 1
    // still lies in segment 0.
    @ParameterizedTest
    @CsvSource({"0, 0", "6499, 0", "6500, 1", "13000, 2", "23999, 3"})
    @DisplayName("Should start the copy at the segment that holds the start position")
    void shouldStartTheCopyAtTheSegmentThatHoldsTheStartPosition(
        long startMillis, int expectedSegment) {
      probeResults.setDefaultProbe(
          defaultProbeBuilder()
              .duration(Duration.ofSeconds(24))
              .keyframes(keyframesAtMillis(0, 6_500, 12_000, 18_000))
              .build());
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofMillis(startMillis)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(session.getStartPosition()).contains(Duration.ofMillis(startMillis));
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .extracting(TranscodeRequest::startSequenceNumber)
          .isEqualTo(expectedSegment);
    }

    @Test
    @DisplayName(
        "Should start only the first-listed variant at the segment that holds the start position when"
            + " the session encodes")
    void
        shouldStartOnlyTheFirstListedVariantAtTheSegmentThatHoldsTheStartPositionWhenTheSessionEncodes() {
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
              .startPosition(Optional.of(Duration.ofMillis(5_381_500)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getVariants()).hasSizeGreaterThan(1);
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .satisfies(request -> {
            assertThat(request.variantLabel()).isEqualTo(session.getVariants().getFirst().label());
            assertThat(request.startSequenceNumber()).isEqualTo(896);
          });
      assertThat(
              new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                  .generateMultivariantPlaylist(session, "token"))
          .contains("#EXT-X-START:TIME-OFFSET=5381.5,PRECISE=YES\n");
    }

    @Test
    @DisplayName(
        "Should start at segment 0 and mark no start when the command has no start position")
    void shouldStartAtSegment0AndMarkNoStartWhenTheCommandHasNoStartPosition() {
      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getStartPosition()).isEmpty();
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .extracting(TranscodeRequest::startSequenceNumber)
          .isEqualTo(0);
      assertThat(
              new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                  .generateMultivariantPlaylist(session, "token"))
          .doesNotContain("#EXT-X-START");
    }

    @Test
    @DisplayName("Should refuse a start position before zero")
    void shouldRefuseAStartPositionBeforeZero() {
      var command =
          createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofMillis(-1)))
              .build();

      var outcome = service.createSession(command);

      assertThat(rejectionOf(outcome))
          .isEqualTo(new CreateStreamSessionRejection.StartPositionOutOfRange());
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      assertThat(runtimeRegistry.findById(command.registration().streamSessionId())).isEmpty();
    }

    // The header of a file cut near 14 s states 30 s. Every playlist of the stream session ends at
    // the scanned media end, where the copied audio ends, so a start position between the two lies
    // past the last segment (ADR 0064).
    @ParameterizedTest
    @ValueSource(longs = {14_250, 20_000})
    @DisplayName(
        "Should finish a resume at or past the scanned media end when the container header"
            + " overstates the source's length")
    void shouldFinishAResumeAtOrPastTheScannedMediaEndWhenTheHeaderOverstatesTheLength(
        long startMillis) {
      var file = seedMediaFileScannedToEndAt(Duration.ofSeconds(30), Duration.ofMillis(14_250));
      var command =
          createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofMillis(startMillis)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getNormalEnd()).contains(Duration.ofMillis(14_250));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // A file that was written to a pipe states no duration, so its header reads as zero. Its
    // scanned
    // media end is the only end that the server knows.
    @Test
    @DisplayName(
        "Should start at the start position's segment when the position lies before the scanned"
            + " media end of a source whose header states no duration")
    void
        shouldStartAtTheStartPositionsSegmentWhenItLiesBeforeTheScannedEndOfASourceWithoutADuration() {
      var file = seedMediaFileScannedToEndAt(Duration.ZERO, Duration.ofMillis(14_250));
      var command =
          createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofSeconds(13)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getStartPosition()).contains(Duration.ofSeconds(13));
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .extracting(TranscodeRequest::startSequenceNumber)
          .isEqualTo(2);
    }

    // A media file whose header states the container duration, and whose keyframe packet scan read
    // keyframes at 0, 6 and 12 s, the video's end one frame before the media end, and the audio's
    // end at the media end.
    private MediaFile seedMediaFileScannedToEndAt(Duration containerDuration, Duration mediaEnd) {
      return seedMediaFileScanned(
          defaultProbeBuilder().duration(containerDuration).build(),
          List.of(
              new SourceStreamEnd(0, mediaEnd.minusMillis(42)), new SourceStreamEnd(1, mediaEnd)));
    }

    // A media file of the probe, whose keyframe packet scan read keyframes at 0, 6 and 12 s and the
    // stream ends.
    private MediaFile seedMediaFileScanned(MediaProbe probe, List<SourceStreamEnd> streamEnds) {
      var file = seedMediaFile();
      var snapshot = new SourceFileSnapshot(1_000_000, Instant.EPOCH);
      probeResults.publish(
          ProbePublication.builder()
              .mediaFileId(file.getId())
              .snapshot(snapshot)
              .probeVersion(ProbeVersion.CURRENT)
              .outcome(
                  ProbeFixture.completeProbeBuilder(probe)
                      .keyframes(
                          new KeyframeKnowledge.PacketScanRequired(
                              KeyframePacketScanReason.NO_CONTAINER_INDEX))
                      .build())
              .build());
      probeResults.publishKeyframePacketScan(
          KeyframePacketScanPublication.builder()
              .mediaFileId(file.getId())
              .snapshot(snapshot)
              .probeVersion(ProbeVersion.CURRENT)
              .keyframes(
                  new KeyframeKnowledge.Known(
                      KeyframePositions.builder()
                          .streamIndex(0)
                          .timeBaseNumerator(1)
                          .timeBaseDenominator(1_000)
                          .source(KeyframePositionSource.PACKET_SCAN)
                          .keyframes(
                              List.of(
                                  new KeyframePosition(0, 0),
                                  new KeyframePosition(6_000, 6_000),
                                  new KeyframePosition(12_000, 12_000)))
                          .build()))
              .streamEnds(streamEnds)
              .build());
      return file;
    }

    @Test
    @DisplayName("Should refuse a start position before zero when the media file does not exist")
    void shouldRefuseAStartPositionBeforeZeroWhenTheMediaFileDoesNotExist() {
      var command =
          createStreamSessionCommandBuilder(UUID.randomUUID(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofNanos(-1)))
              .build();

      assertThat(rejectionOf(service.createSession(command)))
          .isEqualTo(new CreateStreamSessionRejection.StartPositionOutOfRange());
    }

    @Test
    @DisplayName("Should carry the start position in a direct-play session")
    void shouldCarryTheStartPositionInADirectPlaySession() {
      probeResults.setDefaultProbe(directPlayableProbeBuilder().build());
      var command =
          directPlayCommand(seedMediaFile().getId())
              .startPosition(Optional.of(Duration.ofMillis(5_381_500)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
      assertThat(session.getStartPosition()).contains(Duration.ofMillis(5_381_500));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // A player that can select an audio track inside a directly played file switches tracks in
    // place
    // (ADR 0045), so direct play can store a position past the end of the session's own track.
    @Test
    @DisplayName(
        "Should direct-play from a start position past the session's audio track when another audio"
            + " track of the file ends later")
    void shouldDirectPlayFromAStartPositionPastTheSessionsAudioTrackWhenAnotherTrackEndsLater() {
      var command =
          directPlayCommandSelectingAudioTracks(seedMediaFileWhoseSecondAudioTrackEndsLater())
              .startPosition(Optional.of(Duration.ofSeconds(90)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
      assertThat(session.getStartPosition()).contains(Duration.ofSeconds(90));
    }

    @Test
    @DisplayName(
        "Should refuse a direct-play start position at the end of the file's longest audio track")
    void shouldRefuseADirectPlayStartPositionAtTheEndOfTheFilesLongestAudioTrack() {
      var command =
          directPlayCommandSelectingAudioTracks(seedMediaFileWhoseSecondAudioTrackEndsLater())
              .startPosition(Optional.of(Duration.ofSeconds(120)))
              .build();

      var outcome = service.createSession(command);

      assertThat(rejectionOf(outcome))
          .isEqualTo(new CreateStreamSessionRejection.StartPositionOutOfRange());
      assertThat(runtimeRegistry.findById(command.registration().streamSessionId())).isEmpty();
    }

    // The stored path is broken data, which a refusal of the start position would hide.
    @Test
    @DisplayName(
        "Should fail for the unreadable path when a direct-play start position lies at the end of a"
            + " file whose stored path cannot be read")
    void shouldFailForTheUnreadablePathWhenADirectPlayStartPositionLiesAtTheEndOfTheFile() {
      var file = seedMediaFileWhoseSecondAudioTrackEndsLater();
      file.setFilepathUri("file:///media/movies/bad%ZZ.mkv");
      mediaFileRepository.save(file);
      var command =
          directPlayCommandSelectingAudioTracks(file)
              .startPosition(Optional.of(Duration.ofSeconds(120)))
              .build();

      assertThatThrownBy(() -> service.createSession(command))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(runtimeRegistry.findById(command.registration().streamSessionId())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should refuse direct play when an alternate audio track has no known end")
    void shouldRefuseDirectPlayWhenAnAlternateAudioTrackHasNoKnownEnd(boolean explicitStart) {
      var file =
          seedMediaFileScanned(
              directPlayableProbeWithAudioIn("eng", "fra").toBuilder()
                  .duration(Duration.ZERO)
                  .build(),
              List.of(
                  new SourceStreamEnd(0, Duration.ofSeconds(60)),
                  new SourceStreamEnd(1, Duration.ofSeconds(60))));
      var command =
          directPlayCommandSelectingAudioTracks(file)
              .startPosition(explicitStart ? Optional.of(Duration.ZERO) : Optional.empty())
              .build();

      var outcome = service.createSession(command);

      assertThat(rejectionOf(outcome))
          .isEqualTo(new CreateStreamSessionRejection.NoMediaSegments());
      assertThat(runtimeRegistry.findById(command.registration().streamSessionId())).isEmpty();
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // An HLS stream session delivers its own audio track only, so its playlists end with that track
    // (ADR 0064).
    @Test
    @DisplayName(
        "Should finish an HLS resume past the session's audio track when another audio track of the"
            + " file ends later")
    void shouldFinishAnHlsResumePastTheSessionsAudioTrackWhenAnotherTrackEndsLater() {
      var command =
          createStreamSessionCommandBuilder(
                  seedMediaFileWhoseSecondAudioTrackEndsLater().getId(), UUID.randomUUID())
              .startPosition(Optional.of(Duration.ofSeconds(90)))
              .build();

      var session = accepted(service.createSession(command));

      assertThat(session.getNormalEnd()).contains(Duration.ofSeconds(60));
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    }

    // The header states 120 s. A keyframe packet scan read the video and the first audio track to
    // 60 s, and the second audio track to 120 s.
    private MediaFile seedMediaFileWhoseSecondAudioTrackEndsLater() {
      return seedMediaFileScanned(
          directPlayableProbeWithAudioIn("eng", "fra").toBuilder()
              .duration(Duration.ofSeconds(120))
              .build(),
          List.of(
              new SourceStreamEnd(0, Duration.ofSeconds(60)),
              new SourceStreamEnd(1, Duration.ofSeconds(60)),
              new SourceStreamEnd(2, Duration.ofSeconds(120))));
    }

    private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder
        directPlayCommandSelectingAudioTracks(MediaFile file) {
      return directPlayCommand(file.getId())
          .capabilityDeclaration(
              directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(true).build());
    }

    static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
      return StreamSessionFixture.viewerMaximumsThatLeaveNoPicture();
    }
  }

  static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
    return StreamSessionFixture.viewerMaximumsThatLeaveNoPicture();
  }

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig =
        rig.toBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .runtimeRegistry(registry)
            .sessionMutex(sessionMutex)
            .build();
    coordinator = rig.coordinator();
    producerLifecycle = rig.producerLifecycle();
    jobAttemptPauser = rig.jobAttemptPauser();
    uploadBudget = rig.uploadBudget();
    return rig.service();
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }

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

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return rig.createSession(mediaFileId, declaration);
  }

  private Optional<StreamSession> accessSession(StreamSession session) {
    return rig.accessSession(session);
  }

  @Test
  @DisplayName("Should assign session ID and media file when creating session")
  void shouldAssignSessionIdAndMediaFileWhenCreatingSession() {
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getStreamSessionId()).isNotNull();
    assertThat(session.getMediaFileId()).isEqualTo(file.getId());
  }

  @Test
  @DisplayName("Should populate media probe when creating session")
  void shouldPopulateMediaProbeWhenCreatingSession() {
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getMediaProbe()).isNotNull();
  }

  @Test
  @DisplayName("Should populate transcode decision when creating session")
  void shouldPopulateTranscodeDecisionWhenCreatingSession() {
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision()).isNotNull();
  }

  @Test
  @DisplayName("Should start transcode when creating session")
  void shouldStartTranscodeWhenCreatingSession() {
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStarted()).contains(session.getStreamSessionId());
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    "PT0.000999999S, 1",
    "PT0.001S, 1",
    "PT3S, 1",
    "PT12S, 2",
    "PT12.0004S, 2",
    "PT2M5.5S, 21"
  })
  @DisplayName(
      "Should advertise the media playlist's segment count to the job attempt when creating"
          + " session")
  void shouldAdvertiseTheMediaPlaylistSegmentCountToTheJobAttemptWhenCreatingSession(
      Duration mediaDuration, int expectedCount) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).duration(mediaDuration).build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMediaPlaylist(session, StreamSession.defaultVariant(), "token");
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXTINF:"))).hasSize(expectedCount);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .extracting(TranscodeRequest::mediaSegmentCount)
        .containsOnly(expectedCount);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("probesWithoutAMediaSegment")
  @DisplayName(
      "Should reject session creation without starting a job attempt when the probe gives no media"
          + " segment")
  void shouldRejectSessionCreationWithoutStartingJobAttemptWhenTheProbeGivesNoMediaSegment(
      String probedDuration, ProbeOutcome.Success probe) {
    probeResults.setDefaultOutcome(probe);
    var file = seedMediaFile();
    var command = createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoMediaSegments()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  static Stream<Arguments> probesWithoutAMediaSegment() {
    var complete = ProbeFixture.completeProbe(defaultProbeBuilder().build());
    var withoutDuration =
        new ProbeOutcome.Success(
            ProbeContainer.builder()
                .format(complete.container().format())
                .bitrate(complete.container().bitrate())
                .build(),
            complete.streams(),
            new KeyframeKnowledge.NotReported());
    return Stream.of(
        Arguments.of("missing", withoutDuration),
        Arguments.of("zero", probeLasting(Duration.ZERO)));
  }

  private static ProbeOutcome.Success probeLasting(Duration duration) {
    return ProbeFixture.completeProbe(defaultProbeBuilder().duration(duration).build());
  }

  @Test
  @DisplayName("Should preserve non-UTF-8 filepath bytes when creating session")
  void shouldPreserveNonUtf8FilepathBytesWhenCreatingSession() {
    var filepathUri = "file:///media/movies/caf%E9.mkv";
    var file =
        mediaFileRepository.save(
            MediaFile.builder()
                .filepathUri(filepathUri)
                .filename("legacy-name.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getSourcePath()).isEqualTo(Path.of(URI.create(filepathUri)));
  }

  @Test
  @DisplayName("Should reject creation when media file is not found")
  void shouldRejectCreationWhenMediaFileIsNotFound() {
    var invalidId = UUID.randomUUID();
    var profileId = UUID.randomUUID();

    var options = defaultOptions();

    assertThat(service.createSession(createStreamSessionCommand(invalidId, profileId, options)))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.MediaFileNotFound(invalidId)));
  }

  @Test
  @DisplayName("Should return session when session exists")
  void shouldReturnSessionWhenSessionExists() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var retrieved = accessSession(session);

    assertThat(retrieved).isPresent();
    assertThat(retrieved.get().getStreamSessionId()).isEqualTo(session.getStreamSessionId());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("endsOfAStart")
  @DisplayName(
      "Should keep the restarted stream session, its job and its segments when the ended start is"
          + " ended again")
  void shouldKeepTheRestartedStreamSessionItsJobAndItsSegmentsWhenTheEndedStartIsEndedAgain(
      EndOfAStart ending) {
    var ended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    service.endStreamSession(ended.getRegistration());
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
            .build();
    service.startAgain(restarted);
    producerLifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    segmentStore.addSegment(restarted.getRegistration(), "segment0.m4s", "data".getBytes());
    restarted.setLastAccessedAt(Instant.EPOCH);

    ending.end(service, ended.getRegistration());

    assertThat(service.findSession(restarted.getRegistration())).containsSame(restarted);
    assertThat(service.findSession(ended.getRegistration())).isEmpty();
    assertThat(
            transcodeExecutor.isRunning(
                restarted.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(segmentStore.segmentExists(restarted.getRegistration(), "segment0.m4s")).isTrue();
  }

  static Stream<Named<EndOfAStart>> endsOfAStart() {
    return Stream.of(
        Named.of("end", StreamSessionService::endStreamSession),
        Named.of(
            "retention",
            (service, registration) ->
                service.endSessionIfLastAccessedBefore(registration, Instant.MAX, _ -> {})),
        Named.of(
            "disk pressure",
            (service, registration) ->
                service.evictSessionIfLastAccessedBefore(registration, Instant.MAX, _ -> {})));
  }

  private interface EndOfAStart {
    void end(StreamSessionService service, StreamSessionRegistration registration);
  }

  @Test
  @DisplayName("Should update last accessed timestamp when session is retrieved")
  void shouldUpdateLastAccessedTimestampWhenSessionIsRetrieved() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var initialAccess = session.getLastAccessedAt();

    var retrieved = accessSession(session);

    assertThat(retrieved.get().getLastAccessedAt()).isAfterOrEqualTo(initialAccess);
  }

  @Test
  @DisplayName("Should end a direct-play session when it has no producer")
  void shouldEndDirectPlaySessionWhenItHasNoProducer() {
    var session = directPlaySessionBuilder().build();
    runtimeRegistry.save(session);

    service.endStreamSession(session.getRegistration());

    assertThat(runtimeRegistry.findById(session.getStreamSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should play the audio track the viewer switched to when the session prefers another"
          + " language")
  void shouldPlayTheAudioTrackTheViewerSwitchedToWhenTheSessionPrefersAnotherLanguage() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .options(
                        StreamingOptions.builder()
                            .quality(VideoQuality.ORIGINAL)
                            .audioLanguage(Language.EN)
                            .build())
                    .audioTrackPosition(OptionalInt.of(1))
                    .build()));

    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
  }

  @Test
  @DisplayName("Should refuse registration when the stream session ID is still in use")
  void shouldRefuseRegistrationWhenTheStreamSessionIdIsStillInUse() {
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();
    var first = accepted(service.createSession(command));
    var again =
        commandBuilder
            .registration(StreamSessionRegistration.forStartOf(first.getStreamSessionId()))
            .build();
    var started = transcodeExecutor.getStartedRequests().size();

    assertThatThrownBy(() -> service.createSession(again))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(started);
    assertThat(transcodeExecutor.getRunningCount()).isOne();
    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(first);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should register nothing when a stream session starts again while its stream session ID is"
          + " still in use")
  void shouldRegisterNothingWhenAStreamSessionStartsAgainWhileItsStreamSessionIdIsStillInUse(
      StreamDelivery delivery) {
    var first = defaultSessionBuilder().delivery(delivery).build();
    runtimeRegistry.save(first);

    assertThat(service.startAgain(restartOf(first))).isFalse();

    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(first);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should start a stream session again at once when the cleanup of its earlier start has yet"
          + " to run")
  void shouldStartAStreamSessionAgainAtOnceWhenTheCleanupOfItsEarlierStartHasYetToRun(
      StreamDelivery delivery) {
    var first = defaultSessionBuilder().delivery(delivery).build();
    runtimeRegistry.save(first);
    assertThat(producerLifecycle.removeSession(first.getRegistration())).containsSame(first);
    var restarted = restartOf(first);

    assertThat(service.startAgain(restarted)).isTrue();

    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(restarted);
  }

  private static StreamSession restartOf(StreamSession earlier) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
        .delivery(earlier.getDelivery())
        .build();
  }

  @Test
  @DisplayName(
      "Should accept one stream session when two creations with the same stream session ID contend"
          + " for its registration")
  void
      shouldAcceptOneStreamSessionWhenTwoCreationsWithTheSameStreamSessionIdContendForItsRegistration()
          throws Exception {
    var registry = new ParkingFirstRegistrationRegistry();
    var mutex = new ContendedLock();
    sessionMutex = mutex.factory();
    service = serviceWith(transcodeExecutor, registry);
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();
    var id = command.registration().streamSessionId();
    var again = commandBuilder.registration(StreamSessionRegistration.forStartOf(id)).build();

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Outcome<StreamSession, CreateStreamSessionRejection>> parked;
      Future<Outcome<StreamSession, CreateStreamSessionRejection>> contending;
      try {
        parked = threads.submit(() -> service.createSession(command));
        assertThat(registry.parked.await(2, TimeUnit.SECONDS)).isTrue();
        contending = threads.submit(() -> service.createSession(again));
        // The parked creation holds the session mutex, so the other one waits for it there.
        assertThat(mutex.contended.await(2, TimeUnit.SECONDS)).isTrue();
      } finally {
        registry.release.countDown();
      }

      assertThat(accepted(parked.get(2, TimeUnit.SECONDS)))
          .isSameAs(registry.findById(id).orElseThrow());
      assertThatThrownBy(() -> contending.get(2, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
    }

    assertThat(transcodeExecutor.getRunningCount()).isOne();
  }

  @Test
  @DisplayName("Should not resurrect a stream session when it ends during a segment request")
  void shouldNotResurrectStreamSessionWhenItEndsDuringSegmentRequest() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var sessionId = session.getStreamSessionId();
    // The gate runs between accessSession's registry read and its write-back, so ending it here
    // lands inside the check-then-act window a concurrent end would occupy.
    authorityGate.onNextCheck(() -> service.endStreamSession(session.getRegistration()));

    accessSession(session);

    assertThat(runtimeRegistry.findById(sessionId)).isEmpty();
  }

  @Test
  @DisplayName("Should remove session and stop transcode when stream session ends")
  void shouldRemoveSessionAndStopTranscodeWhenStreamSessionEnds() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    service.endStreamSession(session.getRegistration());

    assertThat(accessSession(session)).isEmpty();
    assertThat(transcodeExecutor.getStopped()).contains(session.getStreamSessionId());
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should delete stored segments when ending a stream session fails to stop the transcode")
  void shouldDeleteStoredSegmentsWhenEndingAStreamSessionFailsToStopTranscode() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    segmentStore.addSegment(registration, "segment0.m4s", "data".getBytes());
    transcodeExecutor.failTerminally(registration, TranscodeFailure.OUTPUT_MISMATCH);
    transcodeExecutor.failOnStop(session.getStreamSessionId());

    assertThatThrownBy(() -> service.endStreamSession(registration))
        .isInstanceOf(TranscodeException.class);

    assertThat(accessSession(session)).isEmpty();
    assertThat(segmentStore.segmentExists(registration, "segment0.m4s")).isFalse();
    assertThat(transcodeExecutor.terminalFailure(registration, StreamSession.defaultVariant()))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should throw the stop failure with the deletion failure suppressed when ending a stream"
          + " session fails at both")
  void
      shouldThrowTheStopFailureWithTheDeletionFailureSuppressedWhenEndingAStreamSessionFailsAtBoth() {
    segmentStore = new DeletionFailingSegmentStore();
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var command =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions())
            .build();
    var session = accepted(service.createSession(command));
    var sessionId = session.getStreamSessionId();
    transcodeExecutor.failOnStop(sessionId);

    var endFailure = catchThrowable(() -> service.endStreamSession(session.getRegistration()));

    assertThat(endFailure).hasMessage("Simulated stop failure for session: " + sessionId);
    assertThat(endFailure.getSuppressed())
        .extracting(Throwable::getMessage)
        .containsExactly("Simulated segment deletion failure");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("endsOfAnIdleSession")
  @DisplayName(
      "Should delete stored segments when closing the idle session's playback session fails")
  void shouldDeleteStoredSegmentsWhenClosingTheIdleSessionsPlaybackSessionFails(
      String cause, EndOfAnIdleSession ending) {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", "data".getBytes());
    var failure = new IllegalStateException("The playback session failed to close");

    assertThatThrownBy(() ->
            ending.end(
                service,
                session.getRegistration(),
                _ -> {
                  throw failure;
                }))
        .isSameAs(failure);

    assertThat(accessSession(session)).isEmpty();
    assertThat(segmentStore.segmentExists(session.getRegistration(), "segment0.m4s")).isFalse();
  }

  static Stream<Arguments> endsOfAnIdleSession() {
    EndOfAnIdleSession retention =
        (service, registration, close) ->
            service.endSessionIfLastAccessedBefore(registration, Instant.MAX, close);
    EndOfAnIdleSession diskPressure =
        (service, registration, close) ->
            service.evictSessionIfLastAccessedBefore(registration, Instant.MAX, close);
    return Stream.of(
        Arguments.of("retention", retention), Arguments.of("disk pressure", diskPressure));
  }

  private interface EndOfAnIdleSession {
    void end(
        StreamSessionService service,
        StreamSessionRegistration registration,
        PlaybackSessionClose close);
  }

  @Test
  @DisplayName("Should use the reserved session identifier when dispatching its first job")
  void shouldUseTheReservedSessionIdentifierWhenDispatchingItsFirstJob() {
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var session = accepted(service.createSession(command));

    assertThat(session.getStreamSessionId()).isEqualTo(command.registration().streamSessionId());
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.registration().streamSessionId())
        .isEqualTo(command.registration().streamSessionId());
  }

  @Test
  @DisplayName("Should not restore the stream session when it ends during its first dispatch")
  void shouldNotRestoreTheStreamSessionWhenItEndsDuringItsFirstDispatch() {
    var closingExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TranscodeHandle start(TranscodeRequest request) {
            var handle = super.start(request);
            service.endStreamSession(request.registration());
            return handle;
          }
        };
    service = serviceWith(closingExecutor, runtimeRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(closingExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName("Should not start a producer when the stream session ends before its first dispatch")
  void shouldNotStartAProducerWhenTheStreamSessionEndsBeforeItsFirstDispatch() {
    var closingRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            var registered = super.register(session);
            service.endStreamSession(session.getRegistration());
            return registered;
          }
        };
    service = serviceWith(transcodeExecutor, closingRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  // The upload budget chooses 720p, which finds no free job slot. The copy in its place needs
  // none (ADR 0104). A start holds its mutex to register and again for each dispatch, so the
  // stream session ends between the two dispatches.
  @Test
  @DisplayName(
      "Should start no variant when the stream session ends after its first dispatch is refused")
  void shouldStartNoVariantWhenTheStreamSessionEndsAfterItsFirstDispatchIsRefused() {
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var playing = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    transcodeExecutor.limitJobSlots(0);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    Runnable end = () -> service.endStreamSession(command.registration());
    mutex.afterThisThreadsNextUnlock(() -> mutex.afterThisThreadsNextUnlock(end));

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThat(service.getAllSessions()).containsExactly(playing);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::registration)
        .containsExactly(playing.getRegistration());
  }

  @Test
  @DisplayName(
      "Should keep the restarted stream session when the start before it ends before its first"
          + " dispatch")
  void shouldKeepTheRestartedStreamSessionWhenTheStartBeforeItEndsBeforeItsFirstDispatch() {
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var restarted =
        defaultSessionBuilder()
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();
    mutex.afterThisThreadsNextUnlock(() -> {
      service.endStreamSession(command.registration());
      assertThat(service.startAgain(restarted)).isTrue();
    });

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).containsExactly(restarted);
  }

  @Test
  @DisplayName("Should retain the started producer when the registry returns detached sessions")
  void shouldRetainTheStartedProducerWhenTheRegistryReturnsDetachedSessions() {
    var detachedRegistry = detachedRegistry();
    service = serviceWith(transcodeExecutor, detachedRegistry);
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264()));
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    var created = accepted(service.createSession(command));
    var stored = accessSession(created).orElseThrow();

    assertThat(stored.getRegistration()).isEqualTo(created.getRegistration());
    assertThat(stored.getHandle()).isPresent();
    assertThat(created.getHandle()).isEqualTo(stored.getHandle());
    assertThat(stored.getCurrentSegment()).isEqualTo(created.getCurrentSegment());
    assertThat(stored.getVariantEncoder(StreamSession.defaultVariant()))
        .map(VariantEncoder::encoder)
        .contains(libx264());
  }

  @Test
  @DisplayName(
      "Should keep a newer seek and its selected variant when each lookup returns a detached session")
  void shouldKeepANewerSeekAndItsSelectedVariantWhenEachLookupReturnsADetachedSession() {
    var registry = detachedRegistry();
    var lifecycle =
        StreamingRigFixture.streamingRigBuilder()
            .runtimeRegistry(registry)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(streamingProperties())
            .build()
            .lifecycle();
    var session = defaultLadderSessionBuilder().build();
    var id = session.getStreamSessionId();
    registry.save(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var older = lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s");
    var seek = lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment40.m4s");

    assertThat(lifecycle.recoverResolved(seek).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(lifecycle.recoverResolved(older).result()).isEqualTo(RecoveryResult.SUPERSEDED);
    assertThat(lifecycle.prepareAudioRenditionRequest(reg(id), 1, "init.mp4").variantLabel())
        .isEqualTo("1080p");
    assertThat(
            registry
                .findById(id)
                .orElseThrow()
                .getVariantHandle("1080p")
                .orElseThrow()
                .startSequenceNumber())
        .isEqualTo(40);
    assertThat(registry.findById(id))
        .map(StreamSession::getRegistration)
        .contains(session.getRegistration());
  }

  private static FakeRuntimeStreamSessionRegistry detachedRegistry() {
    return new FakeRuntimeStreamSessionRegistry() {
      @Override
      public Optional<StreamSession> findById(UUID id) {
        return super.findById(id).map(StreamSessionServiceTest::detachedSession);
      }
    };
  }

  private static StreamSession detachedSession(StreamSession source) {
    var copy =
        StreamSession.builder()
            .playbackSessionId(source.getPlaybackSessionId())
            .registration(source.getRegistration())
            .mediaFileId(source.getMediaFileId())
            .authority(source.getAuthority())
            .sourcePath(source.getSourcePath())
            .mediaProbe(source.getMediaProbe())
            .transcodeDecision(source.getTranscodeDecision())
            .options(source.getOptions())
            .createdAt(source.getCreatedAt())
            .variants(source.getVariants())
            .variantEncoders(source.getVariantEncoders())
            .build();
    copy.setCurrentSegment(source.getCurrentSegment());
    source.getVariantHandles().forEach(copy::setVariantHandle);
    return copy;
  }

  @Test
  @DisplayName("Should roll back the session when the first transcode startup fails")
  void shouldRollbackSessionWhenFirstTranscodeStartupFails() {
    var failingExecutor = new FailingStartupTranscodeExecutor(segmentStore);
    service = serviceWith(failingExecutor, runtimeRegistry);
    var file = seedMediaFile();

    var command = createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions());
    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(TranscodeException.class)
        .hasMessage("Simulated transcode startup failure");

    assertStartupRolledBack(failingExecutor);
  }

  @Test
  @DisplayName("Should preserve the startup failure when rollback cleanup fails")
  void shouldPreserveStartupFailureWhenRollbackCleanupFails() {
    var failingExecutor = new FailingStartupTranscodeExecutor(segmentStore);
    failingExecutor.failOnStop();
    service = serviceWith(failingExecutor, runtimeRegistry);
    var file = seedMediaFile();

    var startupFailure =
        catchThrowable(() -> createSession(file.getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(startupFailure)
        .isInstanceOf(TranscodeException.class)
        .hasMessage("Simulated transcode startup failure");
    assertThat(startupFailure.getSuppressed())
        .singleElement()
        .satisfies(cleanupFailure ->
            assertThat(cleanupFailure)
                .isInstanceOf(TranscodeException.class)
                .hasMessage("Simulated rollback cleanup failure"));
    assertStartupRolledBack(failingExecutor);
  }

  @Test
  @DisplayName(
      "Should keep every cleanup failure when stopping and deleting a failed startup both fail")
  void shouldKeepEveryCleanupFailureWhenStoppingAndDeletingAFailedStartupBothFail() {
    segmentStore = new DeletionFailingSegmentStore();
    var failingExecutor = new FailingStartupTranscodeExecutor(segmentStore);
    failingExecutor.failOnStop();
    service = serviceWith(failingExecutor, runtimeRegistry);
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();

    var startupFailure = catchThrowable(() -> service.createSession(command));

    assertThat(startupFailure).hasMessage("Simulated transcode startup failure");
    assertThat(startupFailure.getSuppressed())
        .extracting(Throwable::getMessage)
        .containsExactly(
            "Simulated rollback cleanup failure", "Simulated segment deletion failure");
    // The failed start left the registry, so the next start of the stream session can fail anew.
    var again =
        commandBuilder
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();
    assertThatThrownBy(() -> service.createSession(again))
        .hasMessage("Simulated transcode startup failure");
  }

  @Test
  @DisplayName(
      "Should release the stream session ID and the seek credit when saving an accepted startup"
          + " fails")
  void shouldReleaseTheStreamSessionIdAndTheSeekCreditWhenSavingAnAcceptedStartupFails() {
    var registry = new FailingAcceptedStartupSave();
    service = serviceWith(transcodeExecutor, registry);
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();

    assertThatThrownBy(() -> service.createSession(command))
        .hasMessage("Simulated registry save failure");

    var failed = registry.failed;
    // Rollback deleted the segment; storing it again leaves only the credit to decide.
    segmentStore.addSegment(failed.getRegistration(), "segment0.m4s", new byte[] {1});
    assertThat(
            jobAttemptPauser.runningJobAttemptHasStored(failed, StreamSession.defaultVariant(), 0))
        .isFalse();
    var again =
        commandBuilder
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();
    assertThat(accepted(service.createSession(again)).getRegistration())
        .isEqualTo(again.registration());
  }

  private void assertStartupRolledBack(FailingStartupTranscodeExecutor executor) {
    var attempted = executor.getAttemptedRequests().getFirst().registration();
    assertThat(runtimeRegistry.findById(attempted.streamSessionId())).isEmpty();
    assertThat(executor.getRunningCount()).isZero();
    assertThat(segmentStore.segmentExists(attempted, "startup.m4s")).isFalse();
    assertThat(executor.terminalFailure(attempted, StreamSession.defaultVariant())).isEmpty();
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  @Test
  @DisplayName("Should return a session immediately when creation completes")
  void shouldReturnSessionImmediatelyWhenCreationCompletes() {
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(accessSession(session)).isPresent();
  }

  @Test
  @DisplayName("Should not throw when ending nonexistent stream session")
  void shouldNotThrowWhenEndingNonexistentStreamSession() {
    service.endStreamSession(reg(UUID.randomUUID()));

    assertThat(transcodeExecutor.getStopped()).isEmpty();
  }

  @Test
  @DisplayName("Should return all sessions when multiple sessions created")
  void shouldReturnAllSessionsWhenMultipleSessionsCreated() {
    var file1 = seedMediaFile();
    var file2 = seedMediaFile();
    createSession(file1.getId(), UUID.randomUUID(), defaultOptions());
    createSession(file2.getId(), UUID.randomUUID(), defaultOptions());

    var all = service.getAllSessions();

    assertThat(all).hasSize(2);
  }

  @Test
  @DisplayName("Should return active session count when sessions exist")
  void shouldReturnActiveSessionCountWhenSessionsExist() {
    var file1 = seedMediaFile();
    var file2 = seedMediaFile();
    var session1 = createSession(file1.getId(), UUID.randomUUID(), defaultOptions());
    createSession(file2.getId(), UUID.randomUUID(), defaultOptions());

    service.endStreamSession(session1.getRegistration());

    assertThat(service.getActiveSessionCount()).isEqualTo(1);
  }

  // The refused start holds its mutex to register and again to dispatch. The restart comes after
  // the
  // second time, just before the refused start removes its own stream session.
  @Test
  @DisplayName(
      "Should keep the restarted stream session when the start before it is refused for lack of"
          + " capacity")
  void shouldKeepTheRestartedStreamSessionWhenTheStartBeforeItIsRefusedForLackOfCapacity() {
    var mutexes = new PausingMutexFactory();
    sessionMutex = mutexes;
    var restarted = new AtomicReference<StreamSession>();
    var onNextRegistration = new AtomicReference<Consumer<StreamSession>>();
    onNextRegistration.set(session -> {
      transcodeExecutor.limitJobSlots(0);
      mutexes.afterThisThreadsNextUnlock(
          () -> mutexes.afterThisThreadsNextUnlock(() -> restarted.set(restart(session))));
    });
    var registry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            Optional.ofNullable(onNextRegistration.getAndSet(null))
                .ifPresent(action -> action.accept(session));
            return super.register(session);
          }
        };
    service = serviceWith(transcodeExecutor, registry);
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(restarted.get()).isNotNull();
    assertThat(service.getAllSessions()).containsExactly(restarted.get());
  }

  private static StreamSession anotherStartOf(StreamSession session) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(session.getStreamSessionId()))
        .build();
  }

  private StreamSession restart(StreamSession session) {
    var restart = anotherStartOf(session);
    service.endStreamSession(session.getRegistration());
    assertThat(service.startAgain(restart)).isTrue();
    return restart;
  }

  private void publishFirstSegmentFromTheRunningAttempt(StreamSession session) {
    rig.publishFirstSegmentFromTheRunningAttempt(session);
  }

  // Fails once, saving a stream session whose first job attempt the worker accepted and whose
  // first media segment that attempt already uploaded.
  private final class FailingAcceptedStartupSave extends FakeRuntimeStreamSessionRegistry {

    private StreamSession failed;

    @Override
    public void save(StreamSession session) {
      if (failed != null || session.getHandle().isEmpty()) {
        super.save(session);
        return;
      }

      failed = session;
      publishFirstSegmentFromTheRunningAttempt(session);
      throw new IllegalStateException("Simulated registry save failure");
    }
  }

  // Holds the first registration, which runs under the session mutex, until the test releases it.
  private static final class ParkingFirstRegistrationRegistry
      extends FakeRuntimeStreamSessionRegistry {

    private final CountDownLatch parked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public boolean register(StreamSession session) {
      if (parked.getCount() > 0) {
        parked.countDown();
        awaitRelease();
      }

      return super.register(session);
    }

    private void awaitRelease() {
      try {
        if (!release.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("The test never released the parked registration");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while the registration was parked", e);
      }
    }
  }

  // Signals when a thread waits for the session mutex while another thread holds it.
  private static final class ContendedLock extends ReentrantLock {

    private final CountDownLatch contended = new CountDownLatch(1);

    @Override
    public void lock() {
      if (tryLock()) {
        return;
      }

      contended.countDown();
      super.lock();
    }

    private MutexFactory<StreamSessionRegistration> factory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return ContendedLock.this;
        }
      };
    }
  }

  private static final class DeletionFailingSegmentStore extends FakeSegmentStore {

    @Override
    public void deleteSegmentsOf(StreamSessionRegistration registration) {
      throw new UncheckedIOException(
          "Simulated segment deletion failure", new IOException("The segment folder is read-only"));
    }
  }

  private static final class FailingStartupTranscodeExecutor extends FakeTranscodeExecutor {

    private final FakeSegmentStore segmentStore;
    private boolean failOnStop;
    private final List<TranscodeRequest> attemptedRequests = new ArrayList<>();

    private FailingStartupTranscodeExecutor(FakeSegmentStore segmentStore) {
      this.segmentStore = segmentStore;
    }

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      attemptedRequests.add(request);
      failTerminally(request.registration(), TranscodeFailure.OUTPUT_MISMATCH);
      segmentStore.addSegment(request.registration(), "startup.m4s", new byte[] {1});
      throw new TranscodeException("Simulated transcode startup failure");
    }

    @Override
    public void stop(StreamSessionRegistration registration) {
      super.stop(registration);
      if (failOnStop) {
        throw new TranscodeException("Simulated rollback cleanup failure");
      }
    }

    private void failOnStop() {
      failOnStop = true;
    }

    private List<TranscodeRequest> getAttemptedRequests() {
      return List.copyOf(attemptedRequests);
    }
  }
}
