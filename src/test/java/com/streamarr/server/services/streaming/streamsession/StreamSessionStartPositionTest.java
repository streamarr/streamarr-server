package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.ProbeFixture.hevcMain10Probe;
import static com.streamarr.server.fixtures.ProbeFixture.keyframesAtMillis;
import static com.streamarr.server.fixtures.ProbeFixture.probeWithAudioEnd;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlayCommand;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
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
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeLearnedStreamEndRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Start Position Tests")
class StreamSessionStartPositionTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileRepository mediaFileRepository = rig.mediaFiles();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeLearnedStreamEndRepository learnedStreamEnds = rig.learnedStreamEnds();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final SimpleMeterRegistry meters = rig.meters();
  private final StreamSessionService service = rig.service();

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
        .satisfies(request -> assertThat(request.advertisedEnd()).contains(Duration.ofSeconds(26)));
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
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));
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

  // Only a job attempt learned where the audio ends, so the session pads the audio up to the media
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

  // A copy's segment opens at its keyframe, so a position before the keyframe that opens segment 1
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
  @DisplayName("Should start at segment 0 and mark no start when the command has no start position")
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

  // A file that was written to a pipe states no duration, so its header reads as zero. Its scanned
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

  // A player that can select an audio track inside a directly played file switches tracks in place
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

    assertThat(rejectionOf(outcome)).isEqualTo(new CreateStreamSessionRejection.NoMediaSegments());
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

  private static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
    return StreamSessionFixture.viewerMaximumsThatLeaveNoPicture();
  }

  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    return rig.toBuilder().transcodeExecutor(executor).runtimeRegistry(registry).build().service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private PlaybackSessionService logicalPlayback() {
    return rig.logicalPlayback();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return rig.logicalStart();
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
