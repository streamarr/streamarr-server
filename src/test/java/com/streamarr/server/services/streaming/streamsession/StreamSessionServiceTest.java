package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.ProbeFixture.encodedSourceProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.ProbeFixture.hevcMain10Probe;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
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
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.hevcNvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ContainerCropping;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.Deinterlace;
import com.streamarr.server.domain.streaming.DeinterlaceOutput;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.FieldOrder;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLearnedStreamEndRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.HardwareEncodedFamiliesAndExpectedEncode;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SubtitleProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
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
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Service Tests")
class StreamSessionServiceTest {

  private static final List<String> THE_COPY_AND_ITS_LOWER_VARIANTS =
      List.of("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");

  private static final Pattern CODECS_ATTRIBUTE = Pattern.compile("CODECS=\"([^\"]+)\"");

  private static final StreamingOptions OVER_THE_MAXIMUM_BITRATE =
      StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(14_333_000).build();

  private static final String MISSING_ENCODER_SESSIONS_METRIC =
      "streamarr.streaming.missing_encoder_sessions";

  private static final ExecutionTargetId AV1_WORKER = new ExecutionTargetId("av1-worker");
  private static final ExecutionTargetId H264_WORKER = new ExecutionTargetId("h264-worker");
  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");

  private FakeMediaFileRepository mediaFileRepository;
  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeMediaFileContainerInfoRepository probeResults;
  private CapturingEventPublisher probeEvents;
  private FakeLearnedStreamEndRepository learnedStreamEnds;
  private FakePlaybackAuthorityGate authorityGate;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private StreamSessionService service;
  private SegmentDeliveryCoordinator coordinator;
  private ProducerLifecycleService producerLifecycle;
  private JobAttemptPauser jobAttemptPauser;
  private ServerUploadBudget uploadBudget;
  private SimpleMeterRegistry meters;
  private PlaybackLanguagePreferences languagePreferences = noLanguagePreferences();
  private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
  private final AuthenticatedIdentity serverAdmin =
      AuthenticatedIdentityFixture.accountScopedBuilder().build();
  private ServerSettingsService serverSettings;
  private final List<HeldSwitch> heldSwitches = new ArrayList<>();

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

  @ParameterizedTest
  @CsvSource({"h264", "hevc"})
  @DisplayName("Should report transient capacity when no worker can access the source")
  void shouldReportTransientCapacityWhenNoWorkerCanAccessTheSource(String videoCodec) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec(videoCodec).build());
    transcodeExecutor.setHealthy(false);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(0);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName("Should reject an encode when a connected worker has no verified video encoder")
  void shouldRejectAnEncodeWhenAConnectedWorkerHasNoVerifiedVideoEncoder() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    transcodeExecutor.setHealthy(true);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(1);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should copy video when a connected worker has no verified video encoder")
  void shouldCopyVideoWhenAConnectedWorkerHasNoVerifiedVideoEncoder() {
    transcodeExecutor.setHealthy(true);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(1);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var session = accepted(service.createSession(command));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(service.getAllSessions()).containsExactly(session);
  }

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
  @DisplayName("Should count one copy refusal when every video encoder is busy")
  void shouldCountOneCopyRefusalWhenEveryVideoEncoderIsBusy() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(meters.get("streamarr.streaming.stream_copy_refusals").counter().count())
        .isEqualTo(1.0);
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"0", "1"})
  @DisplayName("Should reject a stream session when no video format is eligible")
  void shouldRejectAStreamSessionWhenNoVideoFormatIsEligible(int availableSlots) {
    transcodeExecutor.setAvailableSlots(availableSlots);
    var file = seedMediaFile();
    var command =
        createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
            .capabilityDeclaration(directPlayOnlyHevcDeclaration())
            .build();

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("missingEncoderCases")
  @DisplayName(
      "Should count the missing encoder of the codec family the server would encode when no connected worker has one")
  void shouldCountTheMissingEncoderOfTheCodecFamilyTheServerWouldEncodeWhenNoConnectedWorkerHasOne(
      MissingEncoderCase missingEncoder) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    connectWorkerEncoding(missingEncoder.workerCodecFamilies());

    var outcome =
        service.createSession(
            createCommandDeclaring(
                declarationBuilderFor(
                        missingEncoder.acceptedCodecFamilies().toArray(ProbedCodecFamily[]::new))
                    .build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions(missingEncoder.expectedCodecFamily())).isOne();
    assertThat(missingEncoderSessions()).isOne();
  }

  // Without a hardware encoder the server prefers H.264 (ADR 0009).
  private static Stream<MissingEncoderCase> missingEncoderCases() {
    return Stream.of(
        MissingEncoderCase.builder()
            .name("H.264 accepted, worker encodes AV1 alone")
            .acceptedCodecFamilies(List.of(H264))
            .workerCodecFamilies(Set.of("av1"))
            .expectedCodecFamily("h264")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 accepted, worker encodes H.264 alone")
            .acceptedCodecFamilies(List.of(AV1))
            .workerCodecFamilies(Set.of("h264"))
            .expectedCodecFamily("av1")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 and H.264 accepted, worker encodes nothing")
            .acceptedCodecFamilies(List.of(AV1, H264))
            .workerCodecFamilies(Set.of())
            .expectedCodecFamily("h264")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 and H.264 accepted, worker encodes HEVC alone")
            .acceptedCodecFamilies(List.of(AV1, H264))
            .workerCodecFamilies(Set.of("hevc"))
            .expectedCodecFamily("h264")
            .build());
  }

  @Builder
  private record MissingEncoderCase(
      String name,
      List<ProbedCodecFamily> acceptedCodecFamilies,
      Set<String> workerCodecFamilies,
      String expectedCodecFamily) {

    @Override
    public String toString() {
      return name;
    }
  }

  // A worker with a busy H.264 encoder connects right after the stream session reads the connected
  // workers. That read refused the stream session for the missing encoder, so the count follows it.
  @Test
  @DisplayName(
      "Should count the missing encoder that refused the stream session when a worker with that"
          + " encoder connects right after the workers are read")
  void
      shouldCountTheMissingEncoderThatRefusedTheStreamSessionWhenAWorkerWithThatEncoderConnectsRightAfterTheWorkersAreRead() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {},
        () ->
            transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
                List.of(connectedWorker(Set.of()), connectedWorker(Set.of("h264")))));

    var outcome =
        service.createSession(createCommandDeclaring(declarationBuilderFor(H264).build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions("h264")).isOne();
    assertThat(missingEncoderSessions()).isOne();
  }

  @Test
  @DisplayName(
      "Should refuse for a missing worker without counting a missing encoder when the read lists no"
          + " connected worker")
  void
      shouldRefuseForAMissingWorkerWithoutCountingAMissingEncoderWhenTheReadListsNoConnectedWorker() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    // The connectivity check still sees the worker, which left before the workers were read.
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(List.of());

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName("Should not count a missing encoder when the worker's accepted encoder is busy")
  void shouldNotCountAMissingEncoderWhenTheWorkersAcceptedEncoderIsBusy() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
        List.of(connectedWorker(Set.of("h264"))));

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName(
      "Should not count a missing encoder when the declaration accepts no codec family that the server encodes")
  void shouldNotCountAMissingEncoderWhenTheDeclarationAcceptsNoCodecFamilyThatTheServerEncodes() {
    connectWorkerEncoding(Set.of());

    var outcome = service.createSession(createCommandDeclaring(directPlayOnlyHevcDeclaration()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions()).isZero();
  }

  // The read saw the worker's busy H.264 encoder. The worker's connection then flaps while the
  // server refuses the stream session: each connectivity check after the read answers the
  // opposite of the one before it, starting disconnected.
  @Test
  @DisplayName(
      "Should refuse for a busy encoder without counting a missing encoder when the worker's"
          + " connection flaps during the refusal")
  void
      shouldRefuseForABusyEncoderWithoutCountingAMissingEncoderWhenTheWorkersConnectionFlapsDuringTheRefusal() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    var executor = new WorkerWithAFlappingConnection();
    executor.setEncodeSlots(Map.of("h264", 0));
    var flappingService = serviceWith(executor, runtimeRegistry);

    var outcome =
        flappingService.createSession(createCommandDeclaring(declarationBuilderFor(H264).build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  private static final class WorkerWithAFlappingConnection extends FakeTranscodeExecutor {

    private final AtomicBoolean read = new AtomicBoolean();
    private final AtomicBoolean connected = new AtomicBoolean(true);

    @Override
    public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
      read.set(true);
      return super.verifiedVideoCodecFamiliesByWorker();
    }

    @Override
    public boolean isHealthy() {
      if (!read.get()) {
        return super.isHealthy();
      }

      return !connected.getAndSet(!connected.get());
    }
  }

  @Test
  @DisplayName(
      "Should not count a missing encoder when the encode it would run has no probed frame rate")
  void shouldNotCountAMissingEncoderWhenTheEncodeItWouldRunHasNoProbedFrameRate() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("vp9").framerate(OptionalDouble.empty()).build());
    connectWorkerEncoding(Set.of());

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions()).isZero();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesThatNeedAFrameRate")
  @DisplayName(
      "Should reject the stream session when the video must be encoded and the probe has no frame"
          + " rate")
  void shouldRejectTheStreamSessionWhenTheVideoMustBeEncodedAndTheProbeHasNoFrameRate(
      EncodeCase encode) {
    var probe = defaultProbeBuilder().videoCodec("hevc").audioCodec(encode.audioCodec());
    var options = StreamingOptions.builder().quality(encode.quality()).build();
    var file = seedMediaFile();
    var profileId = UUID.randomUUID();
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.of(23.976)).build());
    var encoded = createSession(file.getId(), profileId, options);
    service.endStreamSession(encoded.getRegistration());
    var startedRequests = List.copyOf(transcodeExecutor.getStartedRequests());
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(createStreamSessionCommand(file.getId(), profileId, options));

    assertThat(encoded.getTranscodeDecision().transcodeMode()).isEqualTo(encode.encodingMode());
    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEqualTo(startedRequests);
  }

  static Stream<EncodeCase> encodesThatNeedAFrameRate() {
    return Stream.of(
        EncodeCase.builder()
            .audioCodec("aac")
            .quality(VideoQuality.AUTO)
            .encodingMode(TranscodeMode.VIDEO_TRANSCODE)
            .build(),
        EncodeCase.builder()
            .audioCodec("flac")
            .quality(VideoQuality.HIGH_720P)
            .encodingMode(TranscodeMode.FULL_TRANSCODE)
            .build());
  }

  @Builder
  record EncodeCase(String audioCodec, VideoQuality quality, TranscodeMode encodingMode) {}

  @Test
  @DisplayName(
      "Should refuse an encode for its unknown frame rate when the probe outcome names no output"
          + " frame rate")
  void shouldRefuseAnEncodeForItsUnknownFrameRateWhenTheProbeOutcomeNamesNoOutputFrameRate() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").videoPlaybackFacts(Optional.empty()).build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P"})
  @DisplayName(
      "Should refuse an encode for its unknown frame rate before sizing a variant when the picture"
          + " is also too short to encode")
  void
      shouldRefuseAnEncodeForItsUnknownFrameRateBeforeSizingAVariantWhenThePictureIsAlsoTooShortToEncode(
          VideoQuality quality) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .height(1)
            .framerate(OptionalDouble.empty())
            .build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest(name = "{0} in {1}")
  @MethodSource("picturesWithoutArea")
  @DisplayName("Should reject session creation when the displayed picture has no area")
  void shouldRejectSessionCreationWhenTheDisplayedPictureHasNoArea(
      PictureSize picture, VideoQuality quality) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(picture.width())
            .height(picture.height())
            .build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // No worker can change what the probe found, so the answer names the source and counts no missing
  // worker.
  @Test
  @DisplayName(
      "Should refuse the picture size without counting a missing worker when the picture has no area"
          + " and no worker is connected")
  void shouldRefuseThePictureSizeWhenThePictureHasNoAreaAndNoWorkerIsConnected() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(0).height(0).build());
    transcodeExecutor.setHealthy(false);

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(capacityRefusals("no_connected_worker")).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse for missing media segments when the source has neither a duration nor a"
          + " picture area")
  void shouldRefuseForMissingMediaSegmentsWhenTheSourceHasNeitherADurationNorAPictureArea() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().duration(Duration.ZERO).width(0).height(0).build());

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoMediaSegments()));
  }

  // An encode codec counts by its codec profile alone when the worker encodes no picture of the
  // source, so a client that lists no encode codec profile has no encode at all.
  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when no entry lists an encode codec"
          + " profile and the worker encodes no picture of the source")
  void
      shouldRejectTheSessionAsHavingNoEligibleFormatWhenNoEntryListsAnEncodeCodecProfileAndTheWorkerEncodesNoPictureOfTheSource() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(1).height(3).build());

    var outcome =
        service.createSession(createCommandDeclaring(hevcMain10OnlyDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  static Stream<Arguments> picturesWithoutArea() {
    var pictures =
        List.of(
            PictureSize.builder().width(0).height(0).build(),
            PictureSize.builder().width(0).height(1080).build(),
            PictureSize.builder().width(1920).height(0).build());
    return Stream.of(VideoQuality.AUTO, VideoQuality.HIGH_720P)
        .flatMap(quality -> pictures.stream().map(picture -> Arguments.of(picture, quality)));
  }

  @Builder
  record PictureSize(int width, int height) {}

  @ParameterizedTest
  @CsvSource({"CHROMA_444, 1916", "CHROMA_422, 1914"})
  @DisplayName(
      "Should plan even output dimensions when a fixed quality encodes an odd cropped picture")
  void shouldPlanEvenOutputDimensionsWhenAFixedQualityEncodesAnOddCroppedPicture(
      ChromaSubsampling subsampling, int expectedWidth) {
    probeResults.setDefaultProbe(oddCroppedProbe(subsampling).build());
    var options = StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.height()).isEqualTo(1076);
          assertThat(request.width()).isEqualTo(expectedWidth);
        });
    assertThat(playlist).contains(",RESOLUTION=" + expectedWidth + "x1076,");
    assertThat(session.getMediaProbe().displayedSize().height()).isEqualTo(1077);
  }

  @ParameterizedTest
  @CsvSource({"CHROMA_444, 316", "CHROMA_422, 314"})
  @DisplayName(
      "Should plan even output dimensions when Auto encodes a source smaller than the 360p tier's"
          + " box")
  void shouldPlanEvenOutputDimensionsWhenAutoEncodesASourceSmallerThanThe360pTiersBox(
      ChromaSubsampling subsampling, int expectedWidth) {
    probeResults.setDefaultProbe(oddCroppedProbe(subsampling).width(320).height(240).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.height()).isEqualTo(236);
          assertThat(request.width()).isEqualTo(expectedWidth);
        });
    assertThat(playlist).contains(",RESOLUTION=" + expectedWidth + "x236,");
    assertThat(session.getMediaProbe().displayedSize().height()).isEqualTo(237);
  }

  @ParameterizedTest
  @CsvSource({"AUTO", "HIGH_720P"})
  @DisplayName("Should reject an encode when the displayed height cannot contain a chroma sample")
  void shouldRejectAnEncodeWhenTheDisplayedHeightCannotContainAChromaSample(VideoQuality quality) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").height(1).build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"AUTO, 3", "HIGH_720P, 3"})
  @DisplayName("Should reject an encode when every planned output width rounds to zero")
  void shouldRejectAnEncodeWhenEveryPlannedOutputWidthRoundsToZero(
      VideoQuality quality, int height) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(height).build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should encode the next codec family when the preferred family's entries shrink the source"
          + " below the smallest picture")
  void
      shouldEncodeTheNextCodecFamilyWhenThePreferredFamilysEntriesShrinkTheSourceBelowTheSmallestPicture() {
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(4096).height(2).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    av1EntryBuilder().maxWidth(1280).maxHeight(720).build(),
                    h264EntryBuilder().maxWidth(4096).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.transcodeDecision().videoCodecFamily()).isEqualTo("h264");
          assertThat(request.width()).isEqualTo(4096);
          assertThat(request.height()).isEqualTo(2);
        });
  }

  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when every entry shrinks the source"
          + " below the smallest picture")
  void
      shouldRejectTheSessionAsHavingNoEligibleFormatWhenEveryEntryShrinksTheSourceBelowTheSmallestPicture() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(4096).height(2).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(1280).maxHeight(720).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @ParameterizedTest
  @MethodSource("viewerMaximumsThatLeaveNoPicture")
  @DisplayName(
      "Should reject an encode as an invalid picture size when the viewer's maximums leave no"
          + " picture")
  void shouldRejectAnEncodeAsAnInvalidPictureSizeWhenTheViewersMaximumsLeaveNoPicture(
      StreamingOptions options) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  // The worker encodes no picture below two pixels in either direction.
  static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
    return Stream.of(VideoQuality.AUTO, VideoQuality.FULL_HD_1080P)
        .flatMap(quality ->
            Stream.of(
                StreamingOptions.builder().quality(quality).maxHeight(1).build(),
                StreamingOptions.builder().quality(quality).maxWidth(1).build()));
  }

  @Test
  @DisplayName("Should encode at the viewer's maximum height when it is below every Auto tier")
  void shouldEncodeAtTheViewersMaximumHeightWhenItIsBelowEveryAutoTier() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(300).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height, QualityVariant::label)
        .containsExactly(tuple(534, 300, "300p"));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(534);
          assertThat(request.height()).isEqualTo(300);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsForASourceWithoutABitrate")
  @DisplayName(
      "Should dispatch a positive bitrate and advertise it in the playlist when the probe names no"
          + " source bitrate")
  void shouldDispatchAPositiveBitrateAndAdvertiseItInThePlaylistWhenTheProbeNamesNoSourceBitrate(
      UnknownSourceBitrate budget) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").bitrate(0).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), budget.options());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    var audioBitrate = session.getTranscodeDecision().audioDecision().bitrate();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.bitrate()).isEqualTo(budget.videoBitrate()));
    assertThat(playlist)
        .contains(",AVERAGE-BANDWIDTH=" + (budget.videoBitrate() + audioBitrate) + ",");
  }

  // ADR 0050: without a source bitrate, a single variant takes the nominal bitrate of the tier that
  // holds its picture within the maximum bitrate less 128 kb/s of audio. When no audio step leaves
  // the 360p tier's bitrate, the audio takes 96 kb/s and the video the rest, but at least 145 kb/s.
  static Stream<UnknownSourceBitrate> budgetsForASourceWithoutABitrate() {
    return Stream.of(
        unknownSourceBitrate(fixed1080p().build(), 5_000_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(20_000_000).build(), 5_000_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(2_000_000).build(), 1_872_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(700_000).build(), 604_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(100_000).build(), 145_000L),
        unknownSourceBitrate(autoAt300Lines().build(), 800_000L),
        unknownSourceBitrate(autoAt300Lines().maxBitrate(1_000_000).build(), 800_000L),
        unknownSourceBitrate(autoAt300Lines().maxBitrate(20_000_000).build(), 800_000L));
  }

  private static StreamingOptions.StreamingOptionsBuilder fixed1080p() {
    return StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P);
  }

  private static StreamingOptions.StreamingOptionsBuilder autoAt300Lines() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(300);
  }

  private static UnknownSourceBitrate unknownSourceBitrate(
      StreamingOptions options, long videoBitrate) {
    return UnknownSourceBitrate.builder().options(options).videoBitrate(videoBitrate).build();
  }

  @Builder
  record UnknownSourceBitrate(StreamingOptions options, long videoBitrate) {}

  @ParameterizedTest(name = "{0}")
  @MethodSource("fixedQualitiesAndTheirTiersBitrate")
  @DisplayName(
      "Should encode a fixed quality at the nominal bitrate of the tier that holds the encoded"
          + " picture, capped by the source's known bitrate, when the viewer sets no maximum"
          + " bitrate")
  void
      shouldEncodeAFixedQualityAtTheNominalBitrateOfTheTierThatHoldsTheEncodedPictureCappedByTheSourcesKnownBitrateWhenTheViewerSetsNoMaximumBitrate(
          FixedQualitySource fixedQuality) {
    var source = fixedQuality.source();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(source.width())
            .height(source.height())
            .bitrate(fixedQuality.sourceBitrate())
            .build());
    var options = StreamingOptions.builder().quality(fixedQuality.quality()).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.bitrate()).isEqualTo(fixedQuality.videoBitrate()));
  }

  // The 2160p tier's H.264 nominal bitrate is 20 Mb/s, and the 1080p tier's is 5 Mb/s.
  static Stream<FixedQualitySource> fixedQualitiesAndTheirTiersBitrate() {
    var uhd = new PictureSize(3840, 2160);
    return Stream.of(
        fixedQualitySource().quality(VideoQuality.LOW_360P).videoBitrate(800_000L).build(),
        fixedQualitySource().quality(VideoQuality.HIGH_720P).videoBitrate(3_000_000L).build(),
        fixedQualitySource()
            .quality(VideoQuality.FULL_HD_1080P)
            .sourceBitrate(2_000_000L)
            .videoBitrate(2_000_000L)
            .build(),
        fixedQualitySource().quality(VideoQuality.UHD_4K).videoBitrate(5_000_000L).build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .sourceBitrate(0L)
            .videoBitrate(5_000_000L)
            .build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .source(uhd)
            .sourceBitrate(40_000_000L)
            .videoBitrate(20_000_000L)
            .build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .source(uhd)
            .videoBitrate(8_000_000L)
            .build());
  }

  // An 8 Mb/s 1920×1080 source.
  private static FixedQualitySource.FixedQualitySourceBuilder fixedQualitySource() {
    return FixedQualitySource.builder()
        .source(new PictureSize(1920, 1080))
        .sourceBitrate(8_000_000L);
  }

  @Builder
  record FixedQualitySource(
      VideoQuality quality, PictureSize source, long sourceBitrate, long videoBitrate) {}

  // ADR 0050: a variant costs its video bitrate plus the stream session's audio bitrate, here a
  // 128 kb/s stereo AAC encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsThatHoldThe360pTiersBitrateBesideTheAudio")
  @DisplayName(
      "Should encode the single variant within the maximum bitrate less the audio when that leaves"
          + " at least the 360p tier's bitrate")
  void
      shouldEncodeTheSingleVariantWithinTheMaximumBitrateLessTheAudioWhenThatLeavesAtLeastThe360pTiersBitrate(
          SingleVariantOutcome expected) {
    assertSingleVariantAndItsBandwidth(expected);
  }

  static Stream<SingleVariantOutcome> budgetsThatHoldThe360pTiersBitrateBesideTheAudio() {
    return Stream.of(
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(2_000_000).build())
            .picture(new PictureSize(1920, 1080))
            .videoBitrate(1_872_000L)
            .audioBitrate(128_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(1_000_000).build())
            .picture(new PictureSize(1920, 1080))
            .videoBitrate(872_000L)
            .audioBitrate(128_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(
                StreamingOptions.builder()
                    .quality(VideoQuality.AUTO)
                    .maxWidth(500)
                    .maxBitrate(1_000_000)
                    .build())
            .picture(new PictureSize(498, 280))
            .videoBitrate(872_000L)
            .audioBitrate(128_000L)
            .build());
  }

  // Under 896 kb/s, 800 kb/s of video plus 96 kb/s of AAC, no audio step leaves the 360p tier's
  // bitrate. The audio takes 96 kb/s and the video the rest, but at least 145 kb/s, because an
  // encoder reads a zero bitrate as no limit (ADR 0050).
  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsBelowThe360pTiersBitrateBesideTheAudio")
  @DisplayName(
      "Should encode the single variant in the 360p box beside the lowest audio step when no audio"
          + " step leaves the 360p tier's bitrate")
  void
      shouldEncodeTheSingleVariantInThe360pBoxBesideTheLowestAudioStepWhenNoAudioStepLeavesThe360pTiersBitrate(
          SingleVariantOutcome expected) {
    assertSingleVariantAndItsBandwidth(expected);
  }

  static Stream<SingleVariantOutcome> budgetsBelowThe360pTiersBitrateBesideTheAudio() {
    var box360p = new PictureSize(640, 360);
    return Stream.of(
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(700_000).build())
            .picture(box360p)
            .videoBitrate(604_000L)
            .audioBitrate(96_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(100_000).build())
            .picture(box360p)
            .videoBitrate(145_000L)
            .audioBitrate(96_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(
                StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(500_000).build())
            .picture(box360p)
            .videoBitrate(404_000L)
            .audioBitrate(96_000L)
            .build());
  }

  // The 8 Mb/s source's job attempt and its BANDWIDTH and AVERAGE-BANDWIDTH, which add the audio
  // and allow a fifth above the average.
  private void assertSingleVariantAndItsBandwidth(SingleVariantOutcome expected) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").bitrate(8_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), expected.options());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate())
        .isEqualTo(expected.audioBitrate());
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(expected.picture());
          assertThat(request.bitrate()).isEqualTo(expected.videoBitrate());
        });
    var averageBandwidth = expected.videoBitrate() + expected.audioBitrate();
    assertThat(playlist)
        .contains(
            "BANDWIDTH="
                + (averageBandwidth + averageBandwidth / 5)
                + ",AVERAGE-BANDWIDTH="
                + averageBandwidth
                + ",");
  }

  @Builder
  record SingleVariantOutcome(
      StreamingOptions options, PictureSize picture, long videoBitrate, long audioBitrate) {}

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioEncodesAndTheTiersTheyLeave")
  @DisplayName(
      "Should offer a tier only when its video bitrate plus the session's audio bitrate is within"
          + " the viewer's maximum bitrate")
  void shouldOfferATierOnlyWhenItsVideoPlusAudioBitrateIsWithinTheViewersMaximumBitrate(
      TiersBesideEncodedAudio expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(expected.sourceChannels(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate())
        .isEqualTo(expected.audioBitrate());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrderElementsOf(expected.labels());
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  // A stereo DTS source encodes 128 kb/s AAC, and a 7.1 one 768 kb/s E-AC-3 5.1. 720p's 3 Mb/s
  // fits 3.1 Mb/s only without audio, and 480p's 1.5 Mb/s fits 1.8 Mb/s only beside less than 300
  // kb/s, which no multichannel step is.
  static Stream<TiersBesideEncodedAudio> audioEncodesAndTheTiersTheyLeave() {
    var stereo = TiersBesideEncodedAudio.builder().sourceChannels(2).audioBitrate(128_000L);
    var surround = TiersBesideEncodedAudio.builder().sourceChannels(8).audioBitrate(768_000L);
    return Stream.of(
        stereo.maxBitrate(3_100_000).labels(List.of("480p", "360p")).build(),
        stereo.maxBitrate(1_800_000).labels(List.of("480p", "360p")).build(),
        surround.maxBitrate(1_800_000).labels(List.of("360p")).build());
  }

  @Builder
  record TiersBesideEncodedAudio(
      int sourceChannels, long audioBitrate, int maxBitrate, List<String> labels) {}

  @ParameterizedTest
  @CsvSource({"2, 128000", "8, 768000"})
  @DisplayName(
      "Should advertise a BANDWIDTH of at least the video plus audio bitrate for each encoded"
          + " variant when the audio is encoded")
  void
      shouldAdvertiseABandwidthOfAtLeastTheVideoPlusAudioBitrateForEachEncodedVariantWhenTheAudioIsEncoded(
          int sourceChannels, long audioBitrate) {
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createDtsSession(sourceChannels, options);
    var peakBandwidths =
        peakBandwidthsByVariant(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"));

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(audioBitrate);
    assertThat(session.getVariants())
        .isNotEmpty()
        .hasSize(peakBandwidths.size())
        .allSatisfy(variant ->
            assertThat(peakBandwidths.get(variant.label()))
                .isGreaterThanOrEqualTo(variant.videoBitrate() + audioBitrate));
  }

  // ADR 0050: an AAC encode has at most six channels, so a 7.1 track encodes AAC 5.1 at AAC's 5.1
  // bitrate even when the client's AAC entry accepts 8 channels, and the job names that layout.
  @Test
  @DisplayName(
      "Should encode AAC 5.1 and name its layout in the job when the client's AAC entry accepts 8"
          + " channels")
  void shouldEncodeAac51AndNameItsLayoutInTheJobWhenTheClientsAacEntryAccepts8Channels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder()
                .videoCodec("hevc")
                .audioCodec("dts")
                .audioChannels(OptionalInt.of(8))
                .audioChannelLayout(Optional.of("7.1"))
                .build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(8).build()))
            .build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(declaration)
                    .build()));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().audioDecision())
        .isEqualTo(
            AudioDecision.builder()
                .mode(AudioMode.TRANSCODE)
                .codec("aac")
                .channels(6)
                .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ONE))
                .bitrate(384_000L)
                .build());
    assertThat(playlist).contains("CHANNELS=\"6\"");
  }

  // ADR 0050: a 7.1 DTS source encodes E-AC-3 5.1 at 768 kb/s, which leaves less than the 360p
  // tier's 800 kb/s under each of these maximums. The session takes the first audio step that
  // leaves it, and the worker's job and the playlist carry that step.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstStepThatLeavesThe360pTier")
  @DisplayName(
      "Should take the first audio step that leaves the 360p tier's video bitrate when the"
          + " session's audio leaves less under the maximum bitrate")
  void
      shouldTakeTheFirstAudioStepThatLeavesThe360pTiersVideoBitrateWhenTheSessionsAudioLeavesLessUnderTheMaximumBitrate(
          StepUnderMaximum expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    var audio = session.getTranscodeDecision().audioDecision();
    assertThat(audio)
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(
            AudioMode.TRANSCODE, expected.codec(), expected.channels(), expected.bitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(audio));
    assertThat(playlist)
        .contains("CHANNELS=\"" + expected.channels() + "\"")
        .contains("," + expected.codecString() + "\"");
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  // Each step fits from the 360p tier's 800 kb/s plus its bitrate: E-AC-3 5.1 at 448 kb/s from
  // 1,248 kb/s, at 384 from 1,184, and stereo AAC at 128 from 928 and at 96 from 896.
  static Stream<StepUnderMaximum> maximumsAndTheFirstStepThatLeavesThe360pTier() {
    return Stream.of(
        eac351Step().maxBitrate(1_400_000).bitrate(448_000L).build(),
        eac351Step().maxBitrate(1_248_000).bitrate(448_000L).build(),
        eac351Step().maxBitrate(1_247_999).bitrate(384_000L).build(),
        stereoAacStep().maxBitrate(1_000_000).bitrate(128_000L).build(),
        stereoAacStep().maxBitrate(928_000).bitrate(128_000L).build(),
        stereoAacStep().maxBitrate(927_999).bitrate(96_000L).build(),
        stereoAacStep().maxBitrate(896_000).bitrate(96_000L).build());
  }

  private static StepUnderMaximum.StepUnderMaximumBuilder eac351Step() {
    return StepUnderMaximum.builder().codec("eac3").channels(6).codecString("ec-3");
  }

  private static StepUnderMaximum.StepUnderMaximumBuilder stereoAacStep() {
    return StepUnderMaximum.builder().codec("aac").channels(2).codecString("mp4a.40.2");
  }

  @Builder
  record StepUnderMaximum(
      int maxBitrate, String codec, int channels, long bitrate, String codecString) {}

  // Under 896 kb/s, 800 kb/s of video plus 96 kb/s of AAC, no audio step leaves the 360p tier's
  // video bitrate. The audio takes AAC stereo at 96 kb/s and the video the rest in the 360p box,
  // but never less than 145 kb/s, so only a maximum below 241 kb/s is exceeded.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowEveryStepBesideThe360pTier")
  @DisplayName(
      "Should give the video the rest in the 360p box beside the last audio step when no audio step"
          + " leaves the 360p tier's video bitrate")
  void
      shouldGiveTheVideoTheRestInThe360pBoxBesideTheLastAudioStepWhenNoAudioStepLeavesThe360pTiersVideoBitrate(
          VideoBesideTheLastStep expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("aac", 2, 96_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(640, 360));
          assertThat(request.bitrate()).isEqualTo(expected.videoBitrate());
        });
    assertThat(averageBandwidths(playlist)).containsExactly(expected.videoBitrate() + 96_000L);
  }

  static Stream<VideoBesideTheLastStep> maximumsBelowEveryStepBesideThe360pTier() {
    return Stream.of(
        VideoBesideTheLastStep.builder().maxBitrate(600_000).videoBitrate(504_000L).build(),
        VideoBesideTheLastStep.builder().maxBitrate(241_000).videoBitrate(145_000L).build(),
        VideoBesideTheLastStep.builder().maxBitrate(150_000).videoBitrate(145_000L).build());
  }

  @Builder
  record VideoBesideTheLastStep(int maxBitrate, long videoBitrate) {}

  // ADR 0050: a source whose own bitrate is below the 145 kb/s floor still caps the video. Under
  // 200 kb/s the audio takes 96 kb/s and the floor would ask for 145 kb/s, but the 100 kb/s source
  // holds less.
  @Test
  @DisplayName(
      "Should encode the single variant at the source's bitrate when the source's bitrate is below"
          + " the 145 kb/s floor")
  void
      shouldEncodeTheSingleVariantAtTheSourcesBitrateWhenTheSourcesBitrateIsBelowThe145KbpsFloor() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").bitrate(100_000L).build());
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(200_000).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(96_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(640, 360));
          assertThat(request.bitrate()).isEqualTo(100_000L);
        });
    assertThat(averageBandwidths(playlist)).containsExactly(196_000L);
  }

  // E-AC-3 5.1 at 768 kb/s leaves room for the 360p tier at each maximum. At 2,000 kb/s the 480p
  // tier fits beside 448 kb/s, and at 3,500 kb/s the 720p tier does; 640 kb/s gains neither.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAtWhichALowerStepGainsATier")
  @DisplayName(
      "Should take the first lower multichannel step that lets a higher top tier fit when the"
          + " viewer picks Auto")
  void shouldTakeTheFirstLowerMultichannelStepThatLetsAHigherTopTierFitWhenTheViewerPicksAuto(
      TopTierBesideAudio expected) {
    assertTopTierBesideTheAudio(expected);
  }

  static Stream<TopTierBesideAudio> maximumsAtWhichALowerStepGainsATier() {
    return Stream.of(
        TopTierBesideAudio.builder()
            .maxBitrate(2_000_000)
            .audioBitrate(448_000L)
            .labels(List.of("480p", "360p"))
            .build(),
        TopTierBesideAudio.builder()
            .maxBitrate(3_500_000)
            .audioBitrate(448_000L)
            .labels(List.of("720p", "480p", "360p"))
            .build());
  }

  // At 4,000 kb/s 768 kb/s already leaves the 720p tier, and the 1080p tier's 5,000 kb/s fits
  // beside no step. At 1,800 kb/s the 480p tier would fit only beside a stereo step.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAtWhichNoMultichannelStepGainsATier")
  @DisplayName(
      "Should keep the session's audio when no lower multichannel step lets a higher top tier fit"
          + " in Auto")
  void shouldKeepTheSessionsAudioWhenNoLowerMultichannelStepLetsAHigherTopTierFitInAuto(
      TopTierBesideAudio expected) {
    assertTopTierBesideTheAudio(expected);
  }

  static Stream<TopTierBesideAudio> maximumsAtWhichNoMultichannelStepGainsATier() {
    var sessionAudio = TopTierBesideAudio.builder().audioBitrate(768_000L);
    return Stream.of(
        sessionAudio.maxBitrate(4_000_000).labels(List.of("720p", "480p", "360p")).build(),
        sessionAudio.maxBitrate(1_800_000).labels(List.of("360p")).build());
  }

  // A 7.1 DTS source in Auto: its E-AC-3 5.1 audio, its tiers and every AVERAGE-BANDWIDTH.
  private void assertTopTierBesideTheAudio(TopTierBesideAudio expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, expected.audioBitrate());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrderElementsOf(expected.labels());
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  @Builder
  record TopTierBesideAudio(int maxBitrate, long audioBitrate, List<String> labels) {}

  // A fixed 720p quality's variant reaches its full 3,000 kb/s beside E-AC-3 5.1 at 448 kb/s under
  // 3,500 kb/s, but not beside 768 or 640 kb/s.
  @Test
  @DisplayName(
      "Should take a lower multichannel step when it gives a fixed quality's variant its full"
          + " bitrate")
  void shouldTakeALowerMultichannelStepWhenItGivesAFixedQualitysVariantItsFullBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(3_500_000).build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1280, 720));
          assertThat(request.bitrate()).isEqualTo(3_000_000L);
        });
  }

  // Under 3,000 kb/s a fixed 1080p quality's variant gets at most 2,616 kb/s beside 384 kb/s, short
  // of its full 5,000 kb/s, so the session keeps 768 kb/s and the variant gets 2,232 kb/s.
  @Test
  @DisplayName(
      "Should keep the session's audio when no lower multichannel step gives a fixed quality's"
          + " variant its full bitrate")
  void
      shouldKeepTheSessionsAudioWhenNoLowerMultichannelStepGivesAFixedQualitysVariantItsFullBitrate() {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.FULL_HD_1080P)
            .maxBitrate(3_000_000)
            .build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1920, 1080));
          assertThat(request.bitrate()).isEqualTo(2_232_000L);
        });
  }

  // A fixed 720p quality at 1,200 kb/s leaves 432 kb/s beside 768 kb/s E-AC-3 5.1. At 384 kb/s the
  // single variant gets 816 kb/s and keeps the 720p box.
  @Test
  @DisplayName(
      "Should lower the audio and keep the fixed quality's box when the session's audio leaves less"
          + " than the 360p tier's video bitrate")
  void
      shouldLowerTheAudioAndKeepTheFixedQualitysBoxWhenTheSessionsAudioLeavesLessThanThe360pTiersVideoBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(1_200_000).build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 384_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1280, 720));
          assertThat(request.bitrate()).isEqualTo(816_000L);
        });
  }

  // ADR 0052: an encode in Original plays Auto's ladder, so at 1,400 kb/s it takes the audio step
  // that Auto's ladder takes beside an 8-channel DTS source (ADR 0050).
  @Test
  @DisplayName(
      "Should take Auto's audio step when an encode in Original leaves less than the 360p tier's"
          + " video bitrate beside the session's audio")
  void
      shouldTakeAutosAudioStepWhenAnEncodeInOriginalLeavesLessThanThe360pTiersVideoBitrateBesideTheSessionsAudio() {
    var auto =
        createDtsSession(
            8, StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(1_400_000).build());
    var original =
        createDtsSession(
            8,
            StreamingOptions.builder()
                .quality(VideoQuality.ORIGINAL)
                .maxBitrate(1_400_000)
                .build());

    assertThat(original.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(original.getTranscodeDecision().audioDecision())
        .isEqualTo(auto.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::bitrate)
        .isNotEqualTo(768_000L);
    assertThat(original.getVariants()).isEqualTo(auto.getVariants());
  }

  // A copied 640 kb/s AC-3 5.1 track leaves 660 kb/s under 1,300 kb/s. The player declares AC-3 but
  // no E-AC-3, so the copy becomes a 448 kb/s AC-3 5.1 encode.
  @Test
  @DisplayName(
      "Should encode a copied audio track at a lower step when its bitrate leaves less than the"
          + " 360p tier's video bitrate")
  void
      shouldEncodeACopiedAudioTrackAtALowerStepWhenItsBitrateLeavesLessThanThe360pTiersVideoBitrate() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(surroundTrack("ac3").bitrate(OptionalLong.of(640_000L)))
                .declaration(declaration)
                .maxBitrate(1_300_000)
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "ac3", 6, 448_000L);
  }

  // E-AC-3 5.1 is declared, so the server would encode E-AC-3. AAC 5.1 at 384 kb/s leaves 766
  // under 1,150 kb/s and its 320 kb/s step 830; AC-3 5.1 at 640 kb/s leaves 660 under 1,300 kb/s
  // and its 448 kb/s step 852.
  @ParameterizedTest(name = "{0}")
  @MethodSource("surroundCopiesInACodecTheServerEncodes")
  @DisplayName(
      "Should keep surround in the copied codec at a lower step when the server encodes that codec"
          + " and the copy leaves less than the 360p tier's video bitrate")
  void
      shouldKeepSurroundInTheCopiedCodecAtALowerStepWhenTheServerEncodesThatCodecAndTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          CopiedSurroundStep expected) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                Stream.of(AudioCodec.AAC, expected.codec(), AudioCodec.EAC3)
                    .distinct()
                    .map(declared -> audioEntryBuilder(declared).maxChannels(6).build())
                    .toList())
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    surroundTrack(expected.codec().probedName())
                        .bitrate(OptionalLong.of(expected.copiedBitrate())))
                .declaration(declaration)
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(
            AudioMode.TRANSCODE, expected.codec().probedName(), 6, expected.stepBitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  static Stream<CopiedSurroundStep> surroundCopiesInACodecTheServerEncodes() {
    return Stream.of(
        CopiedSurroundStep.builder()
            .codec(AudioCodec.AAC)
            .copiedBitrate(384_000L)
            .maxBitrate(1_150_000)
            .stepBitrate(320_000L)
            .build(),
        CopiedSurroundStep.builder()
            .codec(AudioCodec.AC3)
            .copiedBitrate(640_000L)
            .maxBitrate(1_300_000)
            .stepBitrate(448_000L)
            .build());
  }

  @Builder
  record CopiedSurroundStep(
      AudioCodec codec, long copiedBitrate, int maxBitrate, long stepBitrate) {}

  // A copied AAC 7.1 track at 512 kb/s leaves 638 kb/s under 1,150 kb/s and its 448 kb/s step
  // leaves 702. Beside E-AC-3 5.1, the 384 kb/s E-AC-3 step leaves 766. AAC 5.1 at 320 kb/s leaves
  // 830 and comes before stereo; under 1,184 kb/s the E-AC-3 step already leaves 800.
  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsAndMaximumsForACopiedAac71Track")
  @DisplayName(
      "Should step a copied AAC 7.1 track through AAC 5.1 after E-AC-3 5.1 and before stereo when"
          + " the copy leaves less than the 360p tier's video bitrate")
  void
      shouldStepACopiedAac71TrackThroughAac51AfterEac351AndBeforeStereoWhenTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          Aac71Step expected) {
    var entries = new ArrayList<>(List.of(aacEntryBuilder().maxChannels(8).build()));
    if (expected.declaresEac3()) {
      entries.add(audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build());
    }

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(1)
                        .channels(OptionalInt.of(8))
                        .bitrate(OptionalLong.of(512_000L)))
                .declaration(defaultDeclarationBuilder().audio(entries).build())
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, expected.codec(), 6, expected.bitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  static Stream<Aac71Step> declarationsAndMaximumsForACopiedAac71Track() {
    var aac51 = Aac71Step.builder().codec("aac").bitrate(320_000L).maxBitrate(1_150_000);
    return Stream.of(
        aac51.declaresEac3(false).build(),
        aac51.declaresEac3(true).build(),
        Aac71Step.builder()
            .declaresEac3(true)
            .maxBitrate(1_184_000)
            .codec("eac3")
            .bitrate(384_000L)
            .build());
  }

  @Builder
  record Aac71Step(boolean declaresEac3, int maxBitrate, String codec, long bitrate) {}

  // AAC 4.0 at 384 kb/s leaves 716 under 1,100 kb/s, its 256 step 844; AAC 3.0 at 320 leaves 730
  // under 1,050, its 192 step 858, each step keeping the exact layout before stereo (ADR 0050). AAC
  // carries quad only as channel configuration 0, so quad steps to 128 kb/s stereo, leaving 972.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedAacTracksOfThreeAndFourChannels")
  @DisplayName(
      "Should keep a copied 3- or 4-channel AAC track's layout at its own lower step when AAC"
          + " carries the layout and the copy leaves less than the 360p tier's video bitrate")
  void
      shouldKeepACopied3Or4ChannelAacTracksLayoutAtItsOwnLowerStepWhenAacCarriesTheLayoutAndTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          CopiedAacStep expected) {
    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(1)
                        .channels(OptionalInt.of(expected.stepLayout().getChannels()))
                        .bitrate(OptionalLong.of(expected.copiedBitrate()))
                        .audioProperties(
                            Optional.of(
                                AudioStreamProperties.builder()
                                    .channelLayout(Optional.of(expected.trackLayout()))
                                    .build())))
                .declaration(
                    defaultDeclarationBuilder()
                        .audio(List.of(aacEntryBuilder().maxChannels(6).build()))
                        .build())
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate,
            AudioDecision::channelLayout)
        .containsExactly(
            AudioMode.TRANSCODE,
            "aac",
            expected.stepLayout().getChannels(),
            expected.stepBitrate(),
            Optional.of(expected.stepLayout()));
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  static Stream<CopiedAacStep> copiedAacTracksOfThreeAndFourChannels() {
    return Stream.of(
        CopiedAacStep.builder()
            .trackLayout("4.0")
            .copiedBitrate(384_000L)
            .maxBitrate(1_100_000)
            .stepLayout(ChannelLayout.FOUR_POINT_ZERO)
            .stepBitrate(256_000L)
            .build(),
        CopiedAacStep.builder()
            .trackLayout("3.0")
            .copiedBitrate(320_000L)
            .maxBitrate(1_050_000)
            .stepLayout(ChannelLayout.THREE_POINT_ZERO)
            .stepBitrate(192_000L)
            .build(),
        CopiedAacStep.builder()
            .trackLayout("quad")
            .copiedBitrate(384_000L)
            .maxBitrate(1_100_000)
            .stepLayout(ChannelLayout.STEREO)
            .stepBitrate(128_000L)
            .build());
  }

  @Builder
  record CopiedAacStep(
      String trackLayout,
      long copiedBitrate,
      int maxBitrate,
      ChannelLayout stepLayout,
      long stepBitrate) {}

  // The server does not encode FLAC, so a copied FLAC 5.1 track steps through the server's AC-3 5.1
  // encode only: 448 and 384 kb/s. Under 1,440 kb/s, 448 kb/s leaves 992 for the video. The AC-3
  // encode's own 640 kb/s is not a step.
  @Test
  @DisplayName(
      "Should step a copied track through the server's encode only when the server does not encode"
          + " the copied codec")
  void shouldStepACopiedTrackThroughTheServersEncodeOnlyWhenTheServerDoesNotEncodeTheCopiedCodec() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(surroundTrack("flac").bitrate(OptionalLong.of(2_500_000L)))
                .declaration(declaration)
                .maxBitrate(1_440_000)
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "ac3", 6, 448_000L);
  }

  // A copied 128 kb/s mono AC-3 track leaves 772 kb/s under 900 kb/s. A mono track's only lower
  // step is AAC mono at 96 kb/s, which leaves 804.
  @Test
  @DisplayName(
      "Should step a copied mono track to AAC mono at 96 kb/s when the copy leaves less than the"
          + " 360p tier's video bitrate")
  void
      shouldStepACopiedMonoTrackToAacMonoAt96KbpsWhenTheCopyLeavesLessThanThe360pTiersVideoBitrate() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("ac3")
                        .index(1)
                        .channels(OptionalInt.of(1))
                        .bitrate(OptionalLong.of(128_000L)))
                .declaration(declaration)
                .maxBitrate(900_000)
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "aac", 1, 96_000L);
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  // A 5.1 track at an index after the video stream, whose codec and bitrate each test sets.
  private static StreamInfo.StreamInfoBuilder surroundTrack(String codec) {
    return ProbeFixture.audioStreamBuilder(codec).index(1).channels(OptionalInt.of(6));
  }

  // An HEVC source, which the default declaration cannot copy, beside one audio track, in Auto.
  private StreamSession createSessionCopyingAudio(CopiedAudioSession copied) {
    var probe = defaultProbeBuilder().videoCodec("hevc").build();
    var streams = List.of(ProbeFixture.videoStreamBuilder(probe).build(), copied.track().build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().videoCodec("hevc").streams(streams).build()));
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(copied.maxBitrate())
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(options)
                .capabilityDeclaration(copied.declaration())
                .build()));
  }

  @Builder
  record CopiedAudioSession(
      StreamInfo.StreamInfoBuilder track,
      ClientCapabilityDeclaration declaration,
      int maxBitrate) {}

  // Original copies the H.264 video whatever the viewer's limits, and the server keeps a copied
  // 640 kb/s AC-3 5.1 track beside that copy.
  @Test
  @DisplayName(
      "Should keep a copied audio track when Original copies the video under a low maximum bitrate")
  void shouldKeepACopiedAudioTrackWhenOriginalCopiesTheVideoUnderALowMaximumBitrate() {
    var probe = defaultProbeBuilder().build();
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe).build(),
            ProbeFixture.audioStreamBuilder("ac3")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(640_000L))
                .build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(defaultProbeBuilder().streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();
    var options =
        StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(1_000_000).build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(options)
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "ac3", 6, 640_000L);
  }

  // Original copies the H.264 video whatever the viewer's limits, and the server keeps the audio
  // beside that copy.
  @Test
  @DisplayName(
      "Should keep the session's audio when Original copies the video under a low maximum bitrate")
  void shouldKeepTheSessionsAudioWhenOriginalCopiesTheVideoUnderALowMaximumBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(1_000_000).build();

    var session = createDtsSession(defaultProbeBuilder(), 8, options);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
  }

  // ADR 0050: a copy costs its own video bitrate plus the stream session's audio bitrate, here a
  // 768 kb/s E-AC-3 5.1 encode of a 450 kb/s 7.1 Opus track. The source's 5 Mb/s holds 4.5 Mb/s of
  // video. Original, Auto and a fixed quality whose box holds the source each copy the video.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should advertise the copied video's bitrate plus the encoded audio's bitrate when the"
          + " session copies the video and encodes the audio")
  void
      shouldAdvertiseTheCopiedVideosBitratePlusTheEncodedAudiosBitrateWhenTheSessionCopiesTheVideoAndEncodesTheAudio(
          VideoQuality quality) {
    var session = createCopySessionWithSurroundOpus(quality, OptionalLong.of(4_500_000L));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(playlist).contains("BANDWIDTH=6321600,AVERAGE-BANDWIDTH=5268000,");
  }

  // A known container bitrate holds the copied video and every other track, so counting all of the
  // source's 5 Mb/s as video never falls below the video's own bitrate.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should count the container bitrate as the copied video's bitrate when the session copies"
          + " the video and the probe does not know the video stream's bitrate")
  void
      shouldCountTheContainerBitrateAsTheCopiedVideosBitrateWhenTheSessionCopiesTheVideoAndTheProbeDoesNotKnowTheVideoStreamsBitrate(
          VideoQuality quality) {
    var session = createCopySessionWithSurroundOpus(quality, OptionalLong.empty());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(playlist).contains("BANDWIDTH=6921600,AVERAGE-BANDWIDTH=5768000,");
  }

  // A copied track whose bitrate the probe does not know takes a nominal 128 kb/s, far below a
  // stereo FLAC track's rate. The 2.2 Mb/s source holds 1 Mb/s of video and that track.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should advertise at least the container bitrate when the session copies the video and an"
          + " audio track whose bitrate the probe does not know")
  void
      shouldAdvertiseAtLeastTheContainerBitrateWhenTheSessionCopiesTheVideoAndAnAudioTrackWhoseBitrateTheProbeDoesNotKnow(
          VideoQuality quality) {
    var probe = defaultProbeBuilder().bitrate(2_200_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(1_000_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("flac").index(1).channels(OptionalInt.of(2)).build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), audioEntryBuilder(AudioCodec.FLAC).build()))
            .build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(StreamingOptions.builder().quality(quality).build())
                    .capabilityDeclaration(declaration)
                    .build()));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(128_000L);
    assertThat(playlist).contains("BANDWIDTH=2640000,AVERAGE-BANDWIDTH=2200000,");
  }

  // ADR 0050: a copy of 4.5 Mb/s video beside 768 kb/s E-AC-3 5.1 costs 5,268 kb/s, so it fits a
  // maximum of exactly that much beside the session's audio.
  @Test
  @DisplayName(
      "Should keep the session's audio beside a video copy when the copy's cost equals the maximum"
          + " bitrate")
  void shouldKeepTheSessionsAudioBesideAVideoCopyWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource().options(autoOptions().maxBitrate(5_268_000).build()).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, 5_268_000);
  }

  // ADR 0054: 2,700,000,000 measured video bytes over 2 hours, 2,880,000 bytes of segment framing
  // and 3,676,816 for E-AC-3's 225,001 frames at 48 kHz average 3,007,286 b/s, 3,775,286 with the
  // 768 kb/s E-AC-3: far below the 4.5 Mb/s probed video that no audio step fits beside.
  @Test
  @DisplayName(
      "Should copy the video beside the session's audio when the copy's measured average equals the"
          + " maximum bitrate")
  void
      shouldCopyTheVideoBesideTheSessionsAudioWhenTheCopysMeasuredAverageEqualsTheMaximumBitrate() {
    var measurement =
        new StreamMeasurements(
            StreamMeasurementSource.SAMPLE_TABLE,
            List.of(
                StreamMeasurementFixture.measuredStreamBuilder(0, 2_700_000_000L)
                    .packetCount(172_800)
                    .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(172_800))
                    .measuredDuration(7_200_000)
                    .build()));

    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(3_775_286).build())
                .streamMeasurements(Optional.of(measurement))
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains("AVERAGE-BANDWIDTH=3775286,");
  }

  // ADR 0050: under a maximum below the copy's 5,268 kb/s the audio steps down first, so the video
  // copy keeps the source's full quality. Each maximum is at or above the copy's cost beside its
  // step and below its cost beside the step above.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstAudioStepBesideAVideoCopy")
  @DisplayName(
      "Should take the first audio step at which a video copy fits when the session's audio leaves"
          + " the copy over the maximum bitrate")
  void
      shouldTakeTheFirstAudioStepAtWhichAVideoCopyFitsWhenTheSessionsAudioLeavesTheCopyOverTheMaximumBitrate(
          StepBesideCopy expected) {
    var options =
        StreamingOptions.builder()
            .quality(expected.quality())
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createCopySessionWithSurroundOpus(surroundOpusSource().options(options).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(expected.codec(), expected.channels(), expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  static Stream<StepBesideCopy> maximumsAndTheFirstAudioStepBesideAVideoCopy() {
    var eac351 = StepBesideCopy.builder().quality(VideoQuality.AUTO).codec("eac3").channels(6);
    var aacStereo = StepBesideCopy.builder().quality(VideoQuality.AUTO).codec("aac").channels(2);
    return Stream.of(
        eac351.maxBitrate(5_267_999).bitrate(640_000L).build(),
        eac351.maxBitrate(4_950_000).bitrate(448_000L).build(),
        eac351.maxBitrate(4_884_000).bitrate(384_000L).build(),
        aacStereo.maxBitrate(4_628_000).bitrate(128_000L).build(),
        aacStereo.maxBitrate(4_596_000).bitrate(96_000L).build(),
        StepBesideCopy.builder()
            .quality(VideoQuality.FULL_HD_1080P)
            .maxBitrate(4_950_000)
            .codec("eac3")
            .channels(6)
            .bitrate(448_000L)
            .build());
  }

  @Builder
  record StepBesideCopy(
      VideoQuality quality, int maxBitrate, String codec, int channels, long bitrate) {}

  // At 4,595,999 kb/s even 96 kb/s AAC stereo leaves the 4.5 Mb/s copy over the maximum, so the
  // video is encoded, taking its audio step by its own rule (ADR 0050): E-AC-3 5.1 at 768 kb/s
  // leaves room for 360p, and under 1,400 kb/s the 360p tier's 800 kb/s fits only beside 448 kb/s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowTheCopyBesideEveryAudioStep")
  @DisplayName(
      "Should encode the video beside the encode's own audio step when no audio step fits beside a"
          + " video copy")
  void shouldEncodeTheVideoBesideTheEncodesOwnAudioStepWhenNoAudioStepFitsBesideAVideoCopy(
      EncodeBesideStep expected) {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(expected.maxBitrate()).build())
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  static Stream<EncodeBesideStep> maximumsBelowTheCopyBesideEveryAudioStep() {
    return Stream.of(
        EncodeBesideStep.builder().maxBitrate(4_595_999).bitrate(768_000L).build(),
        EncodeBesideStep.builder().maxBitrate(1_400_000).bitrate(448_000L).build());
  }

  @Builder
  record EncodeBesideStep(int maxBitrate, long bitrate) {}

  // Every job that the worker starts carries the session's audio, and every variant that the
  // multivariant playlist advertises costs at most the maximum bitrate.
  private void assertDeliversTheSessionsAudioWithinTheMaximumBitrate(
      StreamSession session, int maxBitrate) {
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.transcodeDecision().audioDecision())
                .isEqualTo(session.getTranscodeDecision().audioDecision()));
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(maxBitrate));
  }

  // The probe knows the 4.5 Mb/s copied video's bitrate but not the container's, so the copy still
  // costs the video plus E-AC-3 5.1, and under 5 Mb/s it takes 448 kb/s.
  @Test
  @DisplayName(
      "Should lower the audio beside a copy whose video bitrate the probe knows when the probe does"
          + " not know the container bitrate")
  void
      shouldLowerTheAudioBesideACopyWhoseVideoBitrateTheProbeKnowsWhenTheProbeDoesNotKnowTheContainerBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(5_000_000).build())
                .containerBitrate(0L)
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
  }

  // ADR 0050: a copy whose video bitrate and container bitrate are both unknown passes the bitrate
  // check, so the copied stereo AAC track stays a copy under a maximum below its own 128 kb/s.
  @Test
  @DisplayName(
      "Should keep the copied audio track beside a copy when the probe knows neither the copied"
          + " video's bitrate nor the container bitrate")
  void
      shouldKeepTheCopiedAudioTrackBesideACopyWhenTheProbeKnowsNeitherTheCopiedVideosBitrateNorTheContainerBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0L).build());

    var session =
        createSession(
            seedMediaFile().getId(), UUID.randomUUID(), autoOptions().maxBitrate(100_000).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 128_000L);
  }

  // ADR 0050: the 1920×1080 source has no usable frame rate, so it copies over the fixed 720p's
  // box. Beside that copy the server still takes the first audio step that fits: the copy of
  // 4.5 Mb/s video fits 5 Mb/s beside E-AC-3 5.1 at 448 kb/s.
  @Test
  @DisplayName(
      "Should take the first audio step at which a copy fits when a source without a usable frame"
          + " rate copies over the fixed quality's picture box")
  void
      shouldTakeTheFirstAudioStepAtWhichACopyFitsWhenASourceWithoutAUsableFrameRateCopiesOverTheFixedQualitysPictureBox() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(5_000_000).build();

    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource().options(options).framerate(OptionalDouble.empty()).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 448_000L);
  }

  // A Matroska source names no bitrate for its 5 Mb/s video stream. Encoded 768 kb/s E-AC-3 5.1
  // adds its bitrate to the container bitrate, which also holds the source's own audio tracks, so
  // under 5,500 kb/s the copy takes 448 kb/s.
  @Test
  @DisplayName(
      "Should lower encoded audio beside a copy whose video bitrate the probe does not know when the"
          + " container bitrate plus the audio exceeds the maximum bitrate")
  void
      shouldLowerEncodedAudioBesideACopyWhoseVideoBitrateTheProbeDoesNotKnowWhenTheContainerBitratePlusTheAudioExceedsTheMaximumBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(5_500_000).build())
                .videoBitrate(OptionalLong.empty())
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
  }

  // The container bitrate of a Matroska source holds the copied stereo AAC track, so a copy costs
  // its 5 Mb/s alone and fits a 5 Mb/s maximum without changing the audio.
  @Test
  @DisplayName(
      "Should keep the copied audio track beside a copy whose video bitrate the probe does not know"
          + " when the container bitrate equals the maximum bitrate")
  void
      shouldKeepTheCopiedAudioTrackBesideACopyWhoseVideoBitrateTheProbeDoesNotKnowWhenTheContainerBitrateEqualsTheMaximumBitrate() {
    var session =
        createCopySessionWithCopiedStereoAac(
            autoOptions().maxBitrate(5_000_000).build(), OptionalLong.of(192_000L));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
  }

  // No encoded audio step lowers a cost that the container bitrate alone sets, so one bit/s below
  // the 5 Mb/s container bitrate the video is encoded beside the copied track.
  @Test
  @DisplayName(
      "Should encode the video beside the copied audio track when the container bitrate of a copy"
          + " whose video bitrate the probe does not know exceeds the maximum bitrate")
  void
      shouldEncodeTheVideoBesideTheCopiedAudioTrackWhenTheContainerBitrateOfACopyWhoseVideoBitrateTheProbeDoesNotKnowExceedsTheMaximumBitrate() {
    var session =
        createCopySessionWithCopiedStereoAac(
            autoOptions().maxBitrate(4_999_999).build(), OptionalLong.of(192_000L));

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
  }

  // A Matroska source names no bitrate for its video stream, so its 5 Mb/s container bitrate stands
  // in for the copied video. That rate already holds the copied stereo AAC track, so the copy costs
  // the container bitrate alone, whether the probe knows the track's 192 kb/s or not.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedStereoAacTracksBesideACopyOfUnknownVideoBitrate")
  @DisplayName(
      "Should advertise the container bitrate alone when the session copies an audio track that the"
          + " container bitrate holds and the probe knows no bitrate for the copied video")
  void
      shouldAdvertiseTheContainerBitrateAloneWhenTheSessionCopiesAnAudioTrackThatTheContainerBitrateHoldsAndTheProbeKnowsNoBitrateForTheCopiedVideo(
          CopiedTrackBesideCopy copied) {
    var session =
        createCopySessionWithCopiedStereoAac(
            StreamingOptions.builder().quality(copied.quality()).build(), copied.audioBitrate());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(playlist).contains("BANDWIDTH=6000000,AVERAGE-BANDWIDTH=5000000,");
  }

  static Stream<CopiedTrackBesideCopy> copiedStereoAacTracksBesideACopyOfUnknownVideoBitrate() {
    return Stream.of(VideoQuality.ORIGINAL, VideoQuality.AUTO)
        .flatMap(quality ->
            Stream.of(OptionalLong.of(192_000L), OptionalLong.empty())
                .map(audioBitrate ->
                    CopiedTrackBesideCopy.builder()
                        .quality(quality)
                        .audioBitrate(audioBitrate)
                        .build()));
  }

  @Builder
  record CopiedTrackBesideCopy(VideoQuality quality, OptionalLong audioBitrate) {}

  // A copy of 4.5 Mb/s video beside a copied 384 kb/s AAC 5.1 track costs 4,884 kb/s, so it fits a
  // maximum of exactly that much with the track still copied.
  @Test
  @DisplayName(
      "Should keep a copied surround track beside a video copy when the copy's cost equals the"
          + " maximum bitrate")
  void shouldKeepACopiedSurroundTrackBesideAVideoCopyWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session = createCopySessionWithCopiedAac51(4_884_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 6, 384_000L);
  }

  // The player declares E-AC-3 5.1, so the server would encode the track as E-AC-3, but the copied
  // codec's own 320 kb/s 5.1 step comes first and keeps surround beside the video copy. Below
  // 4,820 kb/s, the copy of 4.5 Mb/s video beside that step, the copy takes AAC stereo.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowTheCopyBesideACopiedAac51Track")
  @DisplayName(
      "Should keep surround in the copied codec beside a video copy when the copied audio leaves"
          + " the copy over the maximum bitrate")
  void
      shouldKeepSurroundInTheCopiedCodecBesideAVideoCopyWhenTheCopiedAudioLeavesTheCopyOverTheMaximumBitrate(
          CopiedAac51Step expected) {
    var session = createCopySessionWithCopiedAac51(expected.maxBitrate());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "aac", expected.channels(), expected.bitrate());
  }

  static Stream<CopiedAac51Step> maximumsBelowTheCopyBesideACopiedAac51Track() {
    return Stream.of(
        CopiedAac51Step.builder().maxBitrate(4_883_999).channels(6).bitrate(320_000L).build(),
        CopiedAac51Step.builder().maxBitrate(4_819_999).channels(2).bitrate(128_000L).build());
  }

  @Builder
  record CopiedAac51Step(int maxBitrate, int channels, long bitrate) {}

  // A 5 Mb/s source of 4.5 Mb/s video beside a copyable 384 kb/s AAC 5.1 track, for a player that
  // declares AAC 5.1 and E-AC-3 5.1.
  private StreamSession createCopySessionWithCopiedAac51(int maxBitrate) {
    var probe = defaultProbeBuilder().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(4_500_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(384_000L))
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(autoOptions().maxBitrate(maxBitrate).build())
                .capabilityDeclaration(declaration)
                .build()));
  }

  // A 5 Mb/s source whose probe knows no bitrate for its video stream, beside a copyable stereo
  // AAC track.
  private StreamSession createCopySessionWithCopiedStereoAac(
      StreamingOptions options, OptionalLong audioBitrate) {
    var probe = defaultProbeBuilder().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build()).build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(2))
                .bitrate(audioBitrate)
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(options)
                .build()));
  }

  private StreamSession createCopySessionWithSurroundOpus(
      VideoQuality quality, OptionalLong videoBitrate) {
    return createCopySessionWithSurroundOpus(
        surroundOpusSource()
            .options(StreamingOptions.builder().quality(quality).build())
            .videoBitrate(videoBitrate)
            .build());
  }

  // The declaration lists stereo AAC and 7.1 E-AC-3 but no Opus, so the session encodes the audio.
  private StreamSession createCopySessionWithSurroundOpus(SurroundOpusSource source) {
    var probe =
        defaultProbeBuilder().bitrate(source.containerBitrate()).framerate(source.framerate());
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build()).bitrate(source.videoBitrate()).build(),
            ProbeFixture.audioStreamBuilder("opus")
                .index(1)
                .channels(OptionalInt.of(8))
                .bitrate(OptionalLong.of(450_000L))
                .build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbeBuilder(probe.streams(streams).build())
            .streamMeasurements(source.streamMeasurements())
            .build());
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(source.options())
                .capabilityDeclaration(declaration)
                .build()));
  }

  // A 5 Mb/s source of 4.5 Mb/s video at 24 fps beside a 450 kb/s Opus 7.1 track, played in Auto.
  private static SurroundOpusSource.SurroundOpusSourceBuilder surroundOpusSource() {
    return SurroundOpusSource.builder()
        .options(autoOptions().build())
        .containerBitrate(5_000_000L)
        .videoBitrate(OptionalLong.of(4_500_000L))
        .framerate(OptionalDouble.of(24.0))
        .streamMeasurements(Optional.empty());
  }

  @Builder
  record SurroundOpusSource(
      StreamingOptions options,
      long containerBitrate,
      OptionalLong videoBitrate,
      OptionalDouble framerate,
      Optional<StreamMeasurements> streamMeasurements) {}

  private StreamSession createDtsSession(int sourceChannels, StreamingOptions options) {
    return createDtsSession(defaultProbeBuilder().videoCodec("hevc"), sourceChannels, options);
  }

  // The declaration lists stereo AAC and 7.1 E-AC-3 but no DTS, so the session encodes the audio.
  private StreamSession createDtsSession(
      MediaProbe.MediaProbeBuilder probe, int sourceChannels, StreamingOptions options) {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            probe.audioCodec("dts").audioChannels(OptionalInt.of(sourceChannels)).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(options)
                .capabilityDeclaration(declaration)
                .build()));
  }

  // Each encoded variant's BANDWIDTH, keyed by the label that names its media playlist.
  private static Map<String, Long> peakBandwidthsByVariant(String playlist) {
    return Pattern.compile("#EXT-X-STREAM-INF:BANDWIDTH=(\\d+),.*\n([^/\n]+)/stream\\.m3u8")
        .matcher(playlist)
        .results()
        .collect(
            Collectors.toMap(match -> match.group(2), match -> Long.parseLong(match.group(1))));
  }

  private static List<Long> averageBandwidths(String playlist) {
    return Pattern.compile("AVERAGE-BANDWIDTH=(\\d+)")
        .matcher(playlist)
        .results()
        .map(match -> Long.parseLong(match.group(1)))
        .toList();
  }

  @Test
  @DisplayName(
      "Should offer only the tiers the worker encodes when a narrow picture rounds the smaller"
          + " tiers to zero width")
  void shouldOfferOnlyTheTiersTheWorkerEncodesWhenANarrowPictureRoundsTheSmallerTiersToZeroWidth() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(1080).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height)
        .containsExactly(tuple(2, 1080));
  }

  @Test
  @DisplayName("Should encode a narrow picture when its planned output has positive dimensions")
  void shouldEncodeANarrowPictureWhenItsPlannedOutputHasPositiveDimensions() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(1080).build());
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(2);
          assertThat(request.height()).isEqualTo(1080);
        });
    assertThat(playlist).contains(",RESOLUTION=2x1080,");
  }

  @Test
  @DisplayName("Should preserve odd displayed dimensions when the source video is copied")
  void shouldPreserveOddDisplayedDimensionsWhenTheSourceVideoIsCopied() {
    probeResults.setDefaultProbe(oddCroppedProbe(ChromaSubsampling.CHROMA_444).build());
    var session = createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1917);
          assertThat(request.height()).isEqualTo(1077);
        });
    assertThat(playlist).contains(",RESOLUTION=1917x1077,");
  }

  @Test
  @DisplayName("Should advertise the copied frame rate when the source video is copied")
  void shouldAdvertiseTheCopiedFrameRateWhenTheSourceVideoIsCopied() {
    probeResults.setDefaultProbe(probeAt(VideoPlaybackFactsFixture.FILM_RATE).build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .first()
        .asString()
        .contains("RESOLUTION=1920x1080")
        .contains(",FRAME-RATE=23.976");
  }

  private static MediaProbe.MediaProbeBuilder oddCroppedProbe(ChromaSubsampling subsampling) {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .width(1920)
        .height(1080)
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .chromaSubsampling(Optional.of(subsampling))
                    .codecString(Optional.of("hvc1.1.6.L120.B0"))
                    .containerCropping(
                        Optional.of(
                            ContainerCropping.builder().top(1).bottom(2).left(1).right(2).build()))
                    .build()));
  }

  @Test
  @DisplayName(
      "Should report the unknown frame rate when the video must be encoded and no transcode slot is"
          + " free")
  void shouldReportTheUnknownFrameRateWhenTheVideoMustBeEncodedAndNoTranscodeSlotIsFree() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").framerate(OptionalDouble.empty()).build());
    transcodeExecutor.setAvailableSlots(0);
    var file = seedMediaFile();

    assertThat(
            service.createSession(
                createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions())))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
  }

  @ParameterizedTest
  @CsvSource({"aac, REMUX", "flac, AUDIO_TRANSCODE"})
  @DisplayName(
      "Should copy the video with no encoded variants when the probe has no frame rate and the"
          + " codec is supported")
  void shouldCopyTheVideoWithNoEncodedVariantsWhenTheProbeHasNoFrameRateAndTheCodecIsSupported(
      String audioCodec, TranscodeMode copyMode) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().audioCodec(audioCodec).framerate(OptionalDouble.empty()).build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(copyMode);
    assertThat(session.getVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::outputFrameRate)
        .isEqualTo(Optional.empty());
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P", "ORIGINAL"})
  @DisplayName(
      "Should encode and deinterlace an interlaced H.264 source when the client plays H.264 in any quality")
  void shouldEncodeAndDeinterlaceAnInterlacedH264SourceWhenTheClientPlaysH264InAnyQuality(
      VideoQuality quality) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));
    var started = transcodeExecutor.getStartedRequests().getFirst();

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(started.transcodeDecision().deinterlace())
        .contains(new Deinterlace(FieldOrder.TT, DeinterlaceOutput.ONE_FRAME_PER_FIELD));
    assertThat(started.transcodeDecision().outputFrameRate()).contains(new Fraction(60_000, 1_001));
    assertThat(session.getVariants())
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(60_000, 1_001));
    assertThat(started.outputFrameRate()).contains(new Fraction(60_000, 1_001));
  }

  // Deinterlaced one frame per field, as item 1.15 of the HLS Authoring Specification for Apple
  // Devices recommends, a 30i source runs at 60000/1001. A progressive 29.97 source encoded at 720p
  // keeps its stored rate. RFC 8216 section 4.3.4.2 gives FRAME-RATE to three decimals.
  @ParameterizedTest(name = "{0} source in {1} says FRAME-RATE={2}")
  @CsvSource({
    "TT, AUTO, 59.940",
    "TT, HIGH_720P, 59.940",
    "TT, ORIGINAL, 59.940",
    "BB, AUTO, 59.940",
    "BB, HIGH_720P, 59.940",
    "BB, ORIGINAL, 59.940",
    "PROGRESSIVE, HIGH_720P, 29.970"
  })
  @DisplayName(
      "Should give every encoded variant the encode's output frame rate as FRAME-RATE when the"
          + " source is 30i or progressive 29.97")
  void
      shouldGiveEveryEncodedVariantTheEncodesOutputFrameRateAsFrameRateWhenTheSourceIs30iOrProgressive2997(
          FieldOrder fieldOrder, VideoQuality quality, String frameRate) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(fieldOrder));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .hasSize(session.getVariants().size())
        .isNotEmpty()
        .allSatisfy(line ->
            assertThat(line).containsPattern(",FRAME-RATE=" + Pattern.quote(frameRate) + "(,|$)"));
  }

  // ADR 0052: Original encodes a source that it cannot copy, and that encode plays Auto's ladder
  // within the viewer's limits. The probe reported no keyframes, so no copy carries this
  // progressive source. A maximum of 0 is no maximum.
  @ParameterizedTest
  @CsvSource({"0, 0", "2000000, 0", "0, 720"})
  @DisplayName(
      "Should offer Auto's ladder within the viewer's limits when Original encodes a progressive"
          + " source")
  void shouldOfferAutosLadderWithinTheViewersLimitsWhenOriginalEncodesAProgressiveSource(
      int maxBitrate, int maxHeight) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    var autoOptions =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(maxBitrate)
            .maxHeight(maxHeight)
            .build();
    var originalOptions =
        StreamingOptions.builder()
            .quality(VideoQuality.ORIGINAL)
            .maxBitrate(maxBitrate)
            .maxHeight(maxHeight)
            .build();

    var auto = createSession(seedMediaFile().getId(), UUID.randomUUID(), autoOptions);
    var original = createSession(seedMediaFile().getId(), UUID.randomUUID(), originalOptions);

    assertThat(original.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(auto.getVariants()).hasSizeGreaterThan(1);
    assertThat(original.getVariants()).isEqualTo(auto.getVariants());
    assertThat(original.getTranscodeDecision().audioDecision())
        .isEqualTo(auto.getTranscodeDecision().audioDecision());
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName(
      "Should report missing capacity instead of no eligible format when Auto or Original must"
          + " encode an interlaced source and every encoder is busy")
  void
      shouldReportMissingCapacityInsteadOfNoEligibleFormatWhenAutoOrOriginalMustEncodeAnInterlacedSourceAndEveryEncoderIsBusy(
          VideoQuality quality) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));

    var outcome = service.createSession(interlacedSourceCommand(quality));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // At 25 frames per second a 10 fps entry would need a third of the rate, 8.33, which is below
  // the lowest rate an encode runs at. Deinterlaced one frame per field, the source runs at 50, and
  // a fifth of that is 10 (ADR 0049).
  @Test
  @DisplayName(
      "Should encode an interlaced source at a divided field rate when the capability entry caps the"
          + " frame rate below the stored rate")
  void
      shouldEncodeAnInterlacedSourceAtADividedFieldRateWhenTheCapabilityEntryCapsTheFrameRateBelowTheStoredRate() {
    probeResults.setDefaultOutcome(
        outcomeWithFrameRateRule(
            VideoPlaybackFactsFixture.interlacedRateRule(new Fraction(25, 1), FieldOrder.TT)));
    var declaration =
        defaultDeclarationBuilder().video(List.of(h264EntryBuilder().maxFrameRate(10).build()));

    var session = accepted(service.createSession(createCommandDeclaring(declaration.build())));

    assertThat(session.getVariants())
        .isNotEmpty()
        .extracting(variant -> variant.frameRate().toDouble())
        .containsOnly(10.0);
  }

  // AV1 is encoded in hardware, which the codec preference puts first on a tie, but its entry caps
  // the deinterlaced 59.94 at 29.97 while H.264 keeps it (ADR 0049).
  @Test
  @DisplayName(
      "Should encode an interlaced source in the codec whose entry keeps the field rate when another"
          + " entry caps it")
  void shouldEncodeAnInterlacedSourceInTheCodecWhoseEntryKeepsTheFieldRateWhenAnotherEntryCapsIt() {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(av1EntryBuilder().maxFrameRate(30).build(), h264EntryBuilder().build()));

    var session = accepted(service.createSession(createCommandDeclaring(declaration.build())));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(session.getVariants())
        .isNotEmpty()
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(60_000, 1_001));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO"})
  @DisplayName(
      "Should copy an H.264 source whose stored field order is unspecified when the client plays H.264")
  void shouldCopyAnH264SourceWhoseStoredFieldOrderIsUnspecifiedWhenTheClientPlaysH264(
      VideoQuality quality) {
    var rule = VideoPlaybackFactsFixture.declaredRateRule(new Fraction(30_000, 1_001));
    probeResults.setDefaultOutcome(outcomeWithFrameRateRule(rule));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));

    assertThat(rule.inputs().fieldOrder()).isEmpty();
    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests().getFirst().transcodeDecision().deinterlace())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should copy the video on a merged segment list when the source's keyframes lie 10 s apart")
  void shouldCopyTheVideoOnAMergedSegmentListWhenTheSourcesKeyframesLieTenSecondsApart() {
    // At the 6 s period, the keyframes at 0, 10, 20 and 30 s leave the slots [12 s, 18 s) and
    // [24 s, 30 s) without one, so each joins the segment before it.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(36)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist))
        .containsExactly("10.000000", "10.000000", "10.000000", "6.000000");
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:10\n");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.exactSegmentStarts().orElseThrow().ticks())
              .containsExactly(0L, 10_000L, 20_000L, 30_000L);
          assertThat(request.mediaSegmentCount()).isEqualTo(4);
        });
  }

  @Test
  @DisplayName(
      "Should end the copy playlist at the last keyframe's segment when no keyframe opens the"
          + " final grid interval")
  void shouldEndTheCopyPlaylistAtTheLastKeyframesSegmentWhenNoKeyframeOpensTheFinalGridInterval() {
    // The 6 s grid divides 20 s into four intervals. No keyframe opens [18 s, 20 s), so that
    // interval joins the segment that the keyframe at 12 s opens.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(20))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(6), Duration.ofSeconds(12)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist)).containsExactly("6.000000", "6.000000", "8.000000");
    // RFC 8216 §4.3.3.1: each EXTINF, rounded to the nearest integer, fits the target duration.
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:8\n");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::mediaSegmentCount)
        .isEqualTo(3);
  }

  // No duration bound limits a merged segment (ADR 0093): the keyframe at 6 s opens a segment to
  // the end of the 2 h source, estimated unmeasured at twice the 64,000 bit/s container bitrate
  // over 7,194 s, 115,104,000 bytes, within the 128 MiB cap.
  @Test
  @DisplayName("Should copy the video when the source's keyframes stop long before the media end")
  void shouldCopyTheVideoWhenTheSourcesKeyframesStopLongBeforeTheMediaEnd() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(120))
            .keyframes(keyframesAtMillis(0, 6_000))
            .bitrate(64_000)
            .audioCodec(null)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(mediaPlaylist(session))).containsExactly("6.000000", "7194.000000");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.exactSegmentStarts().orElseThrow().ticks())
        .isEqualTo(List.of(0L, 6_000L));
  }

  // The 2 h source's probe lists one keyframe, so a copy would deliver the whole file as segment
  // 0. Without a measurement, that segment's estimate is twice the 5,000,000 bit/s container
  // bitrate over 7,200 s: 9,000,000,000 bytes, far over the 128 MiB segment cap (ADR 0037).
  @Test
  @DisplayName(
      "Should encode the video on the plain grid when an unmeasured copy would deliver the whole"
          + " file as one segment")
  void
      shouldEncodeTheVideoOnThePlainGridWhenAnUnmeasuredCopyWouldDeliverTheWholeFileAsOneSegment() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(120))
            .keyframes(keyframesAtMillis(0))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.SEGMENT_EXCEEDS_CAP);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.exactSegmentStarts()).isEmpty());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("keyframeTimesTooLargeToPlace")
  @DisplayName("Should encode the video when a stored keyframe time is too large to place")
  void shouldEncodeTheVideoWhenAStoredKeyframeTimeIsTooLargeToPlace(
      String description, KeyframePosition keyframe) {
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1001)
            .timeBaseDenominator(24_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(List.of(new KeyframePosition(0, 0), keyframe))
            .build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(12))
            .keyframes(new KeyframeKnowledge.Known(positions))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // In a 1001/24000 time base, 144 ticks present at 6.006 s, so that keyframe opens segment 1 of
  // the 12 s source.
  static Stream<Arguments> keyframeTimesTooLargeToPlace() {
    return Stream.of(
        Arguments.of(
            "presentation time",
            new KeyframePosition(Long.MAX_VALUE / 1000, Long.MAX_VALUE / 1000)),
        Arguments.of(
            "decode time of an opening keyframe",
            new KeyframePosition(144, Long.MAX_VALUE / 1000)));
  }

  @ParameterizedTest
  @MethodSource("keyframesThatAreNotKnown")
  @DisplayName("Should encode the video when the source's keyframe positions are not known yet")
  void shouldEncodeTheVideoWhenTheSourcesKeyframePositionsAreNotKnownYet(
      KeyframeKnowledge keyframes) {
    probeResults.setDefaultProbe(defaultProbeBuilder().keyframes(keyframes).build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  static Stream<KeyframeKnowledge> keyframesThatAreNotKnown() {
    return ProbeFixture.keyframesThatAreNotKnown();
  }

  @Test
  @DisplayName("Should copy the video when every segment interval holds a keyframe")
  void shouldCopyTheVideoWhenEverySegmentIntervalHoldsAKeyframe() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .keyframes(
                ProbeFixture.keyframesEvery(Duration.ofMillis(5_005), Duration.ofMinutes(120)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName(
      "Should advertise each segment's real duration when the video is copied from an"
          + " irregular-keyframe source")
  void shouldAdvertiseEachSegmentsRealDurationWhenTheVideoIsCopiedFromAnIrregularKeyframeSource() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(keyframesAtMillis(0, 6_500, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist))
        .containsExactly("6.500000", "5.500000", "6.000000", "6.000000");
    // RFC 8216 §4.3.3.1: each EXTINF, rounded to the nearest integer, fits the target duration.
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:7\n");
  }

  @Test
  @DisplayName(
      "Should send each segment's exact start in the source's keyframe ticks when the video is copied")
  void shouldSendEachSegmentsExactStartInTheSourcesKeyframeTicksWhenTheVideoIsCopied() {
    // Keyframes at 0.04, 6.5, 12.5 and 18.5 s on a 90 kHz time base. Segment 0 starts at zero,
    // because it also holds the media before its keyframe.
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(90_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(
                LongStream.of(3_600, 585_000, 1_125_000, 1_665_000)
                    .mapToObj(ticks -> new KeyframePosition(ticks, ticks))
                    .toList())
            .build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(new KeyframeKnowledge.Known(positions))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(
                    List.of(0L, 585_000L, 1_125_000L, 1_665_000L), new Fraction(1, 90_000))));
  }

  // At the 6 s period, the keyframes at 0, 10, 20 and 30 s open segments. The keyframes at 3 and
  // 22 s lie in a slot that another keyframe already opens, and the slots [12 s, 18 s) and
  // [24 s, 30 s) hold none, so each merges into the segment before it.
  @Test
  @DisplayName(
      "Should send one exact start for each merged segment when the copy's keyframes lie unevenly")
  void shouldSendOneExactStartForEachMergedSegmentWhenTheCopysKeyframesLieUnevenly() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(keyframesAtMillis(0, 3_000, 10_000, 20_000, 22_000, 30_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(
                    List.of(0L, 10_000L, 20_000L, 30_000L), new Fraction(1, 1_000))));
  }

  @Test
  @DisplayName("Should send no exact segment starts when the video is encoded")
  void shouldSendNoExactSegmentStartsWhenTheVideoIsEncoded() {
    // The keyframes are known, but the client cannot play HEVC, so the video is encoded.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .videoCodec("hevc")
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request -> assertThat(request.exactSegmentStarts()).isEmpty());
  }

  // At the 6 s period, the 24.5 s media ends 0.5 s into slot 4, so that slot merges into segment 3.
  // An encode has no stored keyframe time base for its starts, so they count whole seconds (ADR
  // 0037, segment list).
  @Test
  @DisplayName(
      "Should send each segment's whole-second start in time base 1/1 when an encode's plain grid"
          + " merges its final slot")
  void shouldSendEachSegmentsWholeSecondStartWhenAnEncodesPlainGridMergesItsFinalSlot() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMillis(24_500))
            .videoCodec("hevc")
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 18_000, 24_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.exactSegmentStarts())
                .hasValue(new ExactSegmentStarts(List.of(0L, 6L, 12L, 18L), new Fraction(1, 1))));
  }

  // At the 6 s period, the keyframe at 12 s opens slot 2 only 14 ms after the segment that the
  // keyframe at 11.986 s opens, so it stays in that segment. A 24 fps encode would have no frame
  // between the two starts (ADR 0037, segment list).
  @Test
  @DisplayName(
      "Should keep a keyframe that presents less than 2 s after a segment's start inside that"
          + " segment when the video is copied")
  void shouldKeepAKeyframeLessThanTwoSecondsAfterASegmentsStartInsideThatSegmentWhenCopied() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(30))
            .keyframes(keyframesAtMillis(0, 11_986, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(List.of(0L, 11_986L, 18_000L), new Fraction(1, 1_000))));
  }

  // The keyframe at 19 s opens slot 3 only when it presents at least 2 s before the media's end, so
  // that the last segment lasts at least 2 s too.
  @ParameterizedTest(name = "media ends at {0} ms")
  @CsvSource({"20000, 3", "21000, 4"})
  @DisplayName(
      "Should open a segment at a keyframe only when it presents at least 2 s before the media's"
          + " end when the video is copied")
  void shouldOpenASegmentAtAKeyframeOnlyWhenItPresentsTwoSecondsBeforeTheMediasEnd(
      long durationMillis, int segmentCount) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMillis(durationMillis))
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 19_000))
            .build());
    var file = seedMediaFile();

    createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.mediaSegmentCount()).isEqualTo(segmentCount);
          assertThat(request.exactSegmentStarts().orElseThrow().ticks())
              .containsExactlyElementsOf(
                  List.of(0L, 6_000L, 12_000L, 19_000L).subList(0, segmentCount));
        });
  }

  private static KeyframeKnowledge keyframesAtMillis(long... presentationTimes) {
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(
                Arrays.stream(presentationTimes)
                    .mapToObj(time -> new KeyframePosition(time, time))
                    .toList())
            .build());
  }

  private static String mediaPlaylist(StreamSession session) {
    return new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
        .generateMediaPlaylist(session, StreamSession.defaultVariant(), "token");
  }

  private static List<String> extinfDurations(String playlist) {
    return playlist
        .lines()
        .filter(line -> line.startsWith("#EXTINF:"))
        .map(line -> line.substring("#EXTINF:".length(), line.indexOf(',')))
        .toList();
  }

  @Nested
  @DisplayName("Encoder choice when a stream session starts")
  class EncoderChoiceWhenAStreamSessionStarts {

    @Test
    @DisplayName(
        "Should hold a chosen encoder backend and preset for every ladder variant when only the"
            + " first-listed variant has a job attempt")
    void
        shouldHoldAChosenEncoderBackendAndPresetForEveryLadderVariantWhenOnlyTheFirstListedHasAJob() {
      useAnHevcSourceThatTheLadderEncodes();
      useWorkers(Map.entry(H264_WORKER, libx264()));

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      var labels = session.getVariants().stream().map(QualityVariant::label).toList();
      assertThat(labels).hasSizeGreaterThan(1);
      assertThat(session.getVariantEncoders())
          .containsOnlyKeys(labels)
          .allSatisfy((_, chosen) ->
              assertThat(chosen).isEqualTo(new VariantEncoder(libx264(), EncoderPreset.FASTER)));
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .extracting(
              TranscodeRequest::variantLabel,
              TranscodeRequest::pinnedEncoder,
              TranscodeRequest::encoderPreset)
          .containsExactly(
              labels.getFirst(), Optional.of(libx264()), Optional.of(EncoderPreset.FASTER));
    }

    @Test
    @DisplayName(
        "Should run a later variant's first job attempt on its chosen backend and preset when a"
            + " hardware worker joins and the preset setting changes after the session starts")
    void
        shouldRunALaterVariantsFirstJobAttemptOnItsChosenBackendAndPresetWhenWorkersAndSettingChange() {
      useAnHevcSourceThatTheLadderEncodes();
      useWorkers(Map.entry(H264_WORKER, libx264()));
      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
      transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
      transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, H264_WORKER));
      accepted(serverSettings.changeEncoderPreset(serverAdmin, "SLOWER"));

      producerLifecycle.prepareRequestedVariant(
          session.getRegistration(), "1080p", "1080p/segment1.m4s");

      assertThat(transcodeExecutor.getStartedRequests().getLast())
          .extracting(
              TranscodeRequest::variantLabel,
              TranscodeRequest::pinnedEncoder,
              TranscodeRequest::encoderPreset)
          .containsExactly("1080p", Optional.of(libx264()), Optional.of(EncoderPreset.FASTER));
      assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "1080p"))
          .contains(H264_WORKER);
    }

    @Test
    @DisplayName(
        "Should choose the hardware backend for every variant when a worker with a free job slot"
            + " offers it after a software one")
    void shouldChooseTheHardwareBackendForEveryVariantWhenAFreeWorkerOffersItAfterASoftwareOne() {
      useAnHevcSourceThatTheLadderEncodes();
      useWorkers(Map.entry(H264_WORKER, libx264()), Map.entry(NVENC_WORKER, h264Nvenc()));

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getVariantEncoders().values())
          .extracting(VariantEncoder::encoder)
          .containsOnly(h264Nvenc());
      assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "480p"))
          .contains(NVENC_WORKER);
    }

    @Test
    @DisplayName(
        "Should choose the software backend for every variant when the hardware worker has no free"
            + " job slot")
    void shouldChooseTheSoftwareBackendForEveryVariantWhenTheHardwareWorkerHasNoFreeJobSlot() {
      useAnHevcSourceThatTheLadderEncodes();
      useWorkers(Map.entry(NVENC_WORKER, h264Nvenc()), Map.entry(H264_WORKER, libx264()));
      transcodeExecutor.limitJobSlots(NVENC_WORKER, 0);

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getVariantEncoders().values())
          .extracting(VariantEncoder::encoder)
          .containsOnly(libx264());
      assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "480p"))
          .contains(H264_WORKER);
    }

    @Test
    @DisplayName(
        "Should choose the software backend that lists 10 bits when the hardware backend of the"
            + " codec family lacks it")
    void shouldChooseTheSoftwareBackendThatListsTenBitsWhenTheHardwareBackendLacksIt() {
      var tenBit = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT));
      useWorkers(Map.entry(NVENC_WORKER, av1Nvenc()), Map.entry(AV1_WORKER, tenBit));
      probeResults.setDefaultProbe(
          hevcMain10Probe(
              new VideoDynamicRange(
                  CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

      var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

      assertThat(session.getTranscodeDecision().videoEncodeFormat())
          .isEqualTo(EncodeFormat.SDR_10_BIT);
      assertThat(session.getVariantEncoders().values())
          .extracting(VariantEncoder::encoder)
          .containsOnly(tenBit);
    }

    @Test
    @DisplayName(
        "Should choose the preset that a ServerAdmin set for every variant when a stream session"
            + " starts")
    void shouldChooseThePresetThatAServerAdminSetForEveryVariantWhenAStreamSessionStarts() {
      useAnHevcSourceThatTheLadderEncodes();
      accepted(serverSettings.changeEncoderPreset(serverAdmin, "MEDIUM"));

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getVariantEncoders().values())
          .isNotEmpty()
          .extracting(VariantEncoder::preset)
          .containsOnly(EncoderPreset.MEDIUM);
      assertThat(transcodeExecutor.getStartedRequests())
          .extracting(TranscodeRequest::encoderPreset)
          .containsOnly(Optional.of(EncoderPreset.MEDIUM));
    }

    // ADR 0098: Automatic runs libx264 at faster, libx265 at veryfast and libsvtav1 at fast.
    @ParameterizedTest
    @MethodSource("automaticPresets")
    @DisplayName(
        "Should choose the Automatic preset of the decision's codec family for every variant when a"
            + " stream session starts")
    void shouldChooseTheAutomaticPresetOfTheDecisionsCodecFamilyForEveryVariantWhenASessionStarts(
        AutomaticPreset automatic) {
      transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, automatic.encoders());
      probeResults.setDefaultProbe(
          defaultProbeBuilder()
              .framerate(OptionalDouble.of(23.976))
              .videoCodec(automatic.sourceCodec())
              .bitrate(8_000_000L)
              .build());

      var session = createSession(seedMediaFile().getId(), automatic.declaration());

      assertThat(session.getTranscodeDecision().videoCodecFamily())
          .isEqualTo(automatic.codecFamily());
      assertThat(session.getVariantEncoders().values())
          .isNotEmpty()
          .extracting(VariantEncoder::preset)
          .containsOnly(automatic.preset());
      assertThat(transcodeExecutor.getStartedRequests())
          .first()
          .extracting(TranscodeRequest::encoderPreset)
          .isEqualTo(Optional.of(automatic.preset()));
    }

    static Stream<AutomaticPreset> automaticPresets() {
      return Stream.of(
          AutomaticPreset.builder()
              .codecFamily("h264")
              .sourceCodec("hevc")
              .declaration(declarationBuilderFor(H264).build())
              .encoders(List.of(libx264()))
              .preset(EncoderPreset.FASTER)
              .build(),
          AutomaticPreset.builder()
              .codecFamily("hevc")
              .sourceCodec("h264")
              .declaration(declarationBuilderFor(HEVC).build())
              .encoders(List.of(libx264(), libx265()))
              .preset(EncoderPreset.VERYFAST)
              .build(),
          AutomaticPreset.builder()
              .codecFamily("av1")
              .sourceCodec("hevc")
              .declaration(declarationBuilderFor(AV1).build())
              .encoders(List.of(libsvtav1()))
              .preset(EncoderPreset.FAST)
              .build());
    }

    @Builder
    record AutomaticPreset(
        String codecFamily,
        String sourceCodec,
        ClientCapabilityDeclaration declaration,
        List<WorkerVerifiedEncoder> encoders,
        EncoderPreset preset) {

      @Override
      public String toString() {
        return codecFamily;
      }
    }

    @Test
    @DisplayName(
        "Should choose no encoder for a copy and the worker's encoder for each lower variant when"
            + " Auto copies the video")
    void shouldChooseNoEncoderForACopyAndTheWorkersEncoderForEachLowerVariantWhenAutoCopies() {
      useWorkers(Map.entry(H264_WORKER, libx264()));

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(session.getVariantEncoders())
          .containsOnlyKeys("720p", "480p", "360p")
          .allSatisfy((_, chosen) ->
              assertThat(chosen).isEqualTo(new VariantEncoder(libx264(), EncoderPreset.FASTER)));
      assertThat(transcodeExecutor.getStartedRequests())
          .singleElement()
          .extracting(TranscodeRequest::pinnedEncoder, TranscodeRequest::encoderPreset)
          .containsExactly(Optional.empty(), Optional.empty());
    }

    @Test
    @DisplayName(
        "Should choose a busy worker's encoder for a copy's lower variants when no free worker has"
            + " one")
    void shouldChooseABusyWorkersEncoderForACopysLowerVariantsWhenNoFreeWorkerHasOne() {
      useWorkers(Map.entry(H264_WORKER, libx264()));
      transcodeExecutor.limitJobSlots(H264_WORKER, 0);

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(session.getVariantEncoders().values())
          .hasSize(3)
          .extracting(VariantEncoder::encoder)
          .containsOnly(libx264());
    }

    // ADR 0086: after a hardware encoder failed, every worker encodes that codec family in software
    // for the rest of the playback session, a copy's lower variants included.
    @Test
    @DisplayName(
        "Should run a copy's lower variants on the software encoder when the hardware encoder of"
            + " their codec family failed earlier in the playback session")
    void shouldRunACopysLowerVariantsInSoftwareWhenTheirHardwareEncoderFailedEarlier() {
      useWorkers(Map.entry(NVENC_WORKER, h264Nvenc()));
      transcodeExecutor.setTargetSoftwareEncoders(NVENC_WORKER, List.of(libx264()));

      var session =
          accepted(
              service.createSession(
                  createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                      .excludedHardwareEncodeCodecFamilies(Set.of("h264"))
                      .build()));
      producerLifecycle.prepareRequestedVariant(
          session.getRegistration(), "720p", "720p/segment0.m4s");

      assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(session.getVariantEncoders().values())
          .hasSize(3)
          .extracting(VariantEncoder::encoder)
          .containsOnly(libx264());
      assertThat(transcodeExecutor.getStartedRequests().getLast())
          .satisfies(job -> {
            assertThat(job.variantLabel()).isEqualTo("720p");
            assertThat(job.pinnedEncoder()).contains(libx264());
            assertThat(job.transcodeDecision().softwareEncoder()).isTrue();
          });
    }

    @Test
    @DisplayName(
        "Should start the copy alone when the worker that would encode its lower variants loses its"
            + " encoder after the decision")
    void shouldStartTheCopyAloneWhenTheWorkerForItsLowerVariantsLosesItsEncoder() {
      useWorkers(Map.entry(H264_WORKER, libx264()));
      transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
      transcodeExecutor.runBeforeNextDecisionEncoderRead(
          () -> transcodeExecutor.setTargetEncoders(H264_WORKER, List.of()));

      var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

      assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(session.getTranscodeDecision().lowerVariantDecision()).isEmpty();
      assertThat(session.getVariants()).isEmpty();
      assertThat(transcodeExecutor.isRunning(session.getRegistration(), "default")).isTrue();
    }

    private void useAnHevcSourceThatTheLadderEncodes() {
      probeResults.setDefaultProbe(
          defaultProbeBuilder()
              .framerate(OptionalDouble.of(23.976))
              .videoCodec("hevc")
              .bitrate(8_000_000L)
              .build());
    }

    // The workers in failover order, each with the one encoder that it advertises.
    @SafeVarargs
    private void useWorkers(Map.Entry<ExecutionTargetId, WorkerVerifiedEncoder>... workers) {
      for (var worker : workers) {
        transcodeExecutor.setTargetEncoders(worker.getKey(), List.of(worker.getValue()));
      }

      transcodeExecutor.setExecutionTargets(Stream.of(workers).map(Map.Entry::getKey).toList());
    }
  }

  @BeforeEach
  void setUp() {
    mediaFileRepository = new FakeMediaFileRepository();
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).build());
    probeEvents = new CapturingEventPublisher();
    learnedStreamEnds = new FakeLearnedStreamEndRepository(probeResults);
    authorityGate = new FakePlaybackAuthorityGate();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    meters = new SimpleMeterRegistry();
    serverSettings =
        new ServerSettingsService(
            new FakeAuthorizationService(serverAdmin), new FakeServerSettingsRepository(), _ -> {});
    service = serviceWith(transcodeExecutor, runtimeRegistry);
  }

  // Runs after a failed test too. A switch that cannot finish does not keep the next one held.
  @AfterEach
  void finishTheHeldSwitches() {
    assertSoftly(softly ->
        heldSwitches.forEach(
            held -> softly.assertThatCode(held::finish).doesNotThrowAnyException()));
  }

  private static StreamingProperties streamingProperties() {
    return StreamingProperties.builder()
        .targetSegmentDuration(Duration.ofSeconds(6))
        .sessionTimeout(Duration.ofSeconds(60))
        .build();
  }

  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, RuntimeStreamSessionRegistry registry) {
    var properties = streamingProperties();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(executor.heldSegmentRequests())
            .sessionMutex(sessionMutex)
            .build();
    coordinator = rig.coordinator();
    producerLifecycle = rig.lifecycle();
    jobAttemptPauser = rig.jobAttemptPauser();
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(serverSettings)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .otherInstances(Map::of)
            .properties(properties)
            .meterRegistry(meters)
            .build();
    return streamSessionServiceBuilder()
        .uploadBudget(uploadBudget)
        .mediaFileRepository(mediaFileRepository)
        .connectedWorkers(executor)
        .segmentStore(segmentStore)
        .playbackProbeService(
            playbackProbeServiceBuilder(probeResults)
                .eventPublisher(probeEvents)
                .learnedStreamEnds(learnedStreamEnds)
                .build())
        .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(properties)
        .authorityGate(authorityGate)
        .runtimeRegistry(registry)
        .producerLifecycle(producerLifecycle)
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .serverSettings(serverSettings)
        .sessionMedia(
            new SessionMediaChooser(
                (profileId, file) -> languagePreferences.languagePreferenceFor(profileId, file),
                (_, _) -> StreamSessionSubtitles.none()))
        .build();
  }

  private double capacityRefusals(String cause) {
    var counter =
        meters.find("streamarr.streaming.capacity_refusals").tag("cause", cause).counter();
    if (counter == null) {
      return 0;
    }

    return counter.count();
  }

  private double missingEncoderSessions(String codecFamily) {
    return meters
        .find(MISSING_ENCODER_SESSIONS_METRIC)
        .tag("codec_family", codecFamily)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private double missingEncoderSessions() {
    return meters.find(MISSING_ENCODER_SESSIONS_METRIC).counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private static WorkerVerifiedCodecFamilies connectedWorker(Set<String> codecFamilies) {
    return WorkerVerifiedCodecFamilies.builder()
        .workerId(UUID.randomUUID())
        .codecFamilies(codecFamilies)
        .build();
  }

  // One connected worker that encodes exactly these codec families, with free slots for each.
  private void connectWorkerEncoding(Set<String> codecFamilies) {
    transcodeExecutor.setEncodableVideoCodecFamilies(codecFamilies);
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
        List.of(connectedWorker(codecFamilies)));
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

  @Test
  @DisplayName("Should encode the video when only two capability entries together accept the copy")
  void shouldEncodeTheVideoWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy() {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var session = createSession(seedMediaFile().getId(), uhdAt30AndHdAt60Declaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
  }

  @Test
  @DisplayName(
      "Should start Original with an encode in Auto when only two capability entries together"
          + " accept the copy")
  void shouldStartOriginalWithAnEncodeInAutoWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy() {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var snapshot =
        accepted(
            logicalPlayback()
                .start(
                    logicalStart()
                        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
                        .capabilityDeclaration(uhdAt30AndHdAt60Declaration())
                        .build()));

    assertThatOriginalStartedWithAnEncodeInAuto(snapshot);
  }

  // Auto and a fixed quality start playback that may copy or encode the video.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "UHD_4K"})
  @DisplayName(
      "Should encode the video in Auto or a fixed quality when only two capability entries"
          + " together accept the copy")
  void shouldEncodeTheVideoInAutoOrAFixedQualityWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy(
      VideoQuality quality) {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var attempt = startPlayback(quality, uhdAt30AndHdAt60Declaration());

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode())
                    .isEqualTo(TranscodeMode.VIDEO_TRANSCODE));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "UHD_4K", "ORIGINAL"})
  @DisplayName(
      "Should copy the video in Auto, a fixed quality or Original when one capability entry accepts"
          + " the copy")
  void shouldCopyTheVideoInAutoAFixedQualityOrOriginalWhenOneCapabilityEntryAcceptsTheCopy(
      VideoQuality quality) {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(3840).maxHeight(2160).build()))
            .build();

    var attempt = startPlayback(quality, declaration);

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode())
                    .isEqualTo(TranscodeMode.REMUX));
  }

  // A phone records portrait video as a portrait picture, so a landscape maximum bounds it turned.
  @Test
  @DisplayName(
      "Should copy a portrait source when its picture fits the capability entry's maximum turned on"
          + " its side")
  void shouldCopyAPortraitSourceWhenItsPictureFitsTheCapabilityEntrysMaximumTurnedOnItsSide() {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 1920)).build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when its longer side exceeds the capability entry's larger"
          + " maximum")
  void shouldEncodeAPortraitSourceWhenItsLongerSideExceedsTheCapabilityEntrysLargerMaximum() {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 2400)).build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // Decoder limits bound decoded frames, so the container's cropping does not shrink the picture
  // that a capability entry's maximum bounds.
  @Test
  @DisplayName(
      "Should encode the video when its decoded picture exceeds the capability entry's maximum and"
          + " the container crops it to fit")
  void
      shouldEncodeTheVideoWhenItsDecodedPictureExceedsTheCapabilityEntrysMaximumAndTheContainerCropsItToFit() {
    var croppedTo1920x1080 = ContainerCropping.builder().top(0).bottom(8).left(0).right(0).build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .width(1920)
            .height(1088)
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .frameRateRule(
                            VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                        .containerCropping(Optional.of(croppedTo1920x1080))
                        .videoProperties(
                            Optional.of(
                                VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                        .build()))
            .build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // An 8-bit SDR H.264 High profile source at level 5.1 and 24 fps that probe version 5 described.
  private static MediaProbe.MediaProbeBuilder probeVersion5At24(PictureSize decodedSize) {
    return defaultProbeBuilder()
        .width(decodedSize.width())
        .height(decodedSize.height())
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .videoProperties(
                        Optional.of(
                            VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                                .codecLevel(OptionalInt.of(51))
                                .build()))
                    .build()));
  }

  // A player that plays H.264 up to 1920×1080.
  private static ClientCapabilityDeclaration landscapeHdDeclaration() {
    return defaultDeclarationBuilder()
        .video(List.of(h264EntryBuilder().maxWidth(1920).maxHeight(1080).build()))
        .build();
  }

  // ADR 0050: outside Original, the server copies the video only when the source fits every one
  // of the viewer's limits.
  @Test
  @DisplayName(
      "Should encode the fixed quality's picture box when a copyable source is larger than the box")
  void shouldEncodeTheFixedQualitysPictureBoxWhenACopyableSourceIsLargerThanTheBox() {
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1280);
          assertThat(request.height()).isEqualTo(720);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copyableSourcesOverOneViewerLimit")
  @DisplayName(
      "Should encode the video in Auto when a copyable source exceeds one of the viewer's limits")
  void shouldEncodeTheVideoInAutoWhenACopyableSourceExceedsOneOfTheViewersLimits(
      SourceAndLimits sourceAndLimits) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().bitrate(sourceAndLimits.sourceBitrate()).build());

    var session =
        createSession(seedMediaFile().getId(), UUID.randomUUID(), sourceAndLimits.options());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrder("720p", "480p", "360p");
  }

  // The 1920×1080 H.264 source fits the default declaration, so only a viewer's limit refuses the
  // copy. Each limit also leaves out the 1080p tier. A source whose bitrate is unknown passes the
  // maximum bitrate, but its picture must still fit the maximum width (ADR 0050).
  static Stream<SourceAndLimits> copyableSourcesOverOneViewerLimit() {
    return Stream.of(
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1919).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxHeight(1079).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxBitrate(4_000_000).build())
            .sourceBitrate(40_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1919).maxBitrate(4_000_000).build())
            .sourceBitrate(0L)
            .build());
  }

  private static StreamingOptions.StreamingOptionsBuilder autoOptions() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO);
  }

  @Builder
  record SourceAndLimits(StreamingOptions options, long sourceBitrate) {}

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcesWithinEveryViewerLimit")
  @DisplayName("Should copy the video when the source fits every one of the viewer's limits")
  void shouldCopyTheVideoWhenTheSourceFitsEveryOneOfTheViewersLimits(
      SourceAndLimits sourceAndLimits) {
    assertCopiesTheVideo(sourceAndLimits);
  }

  static Stream<SourceAndLimits> sourcesWithinEveryViewerLimit() {
    return Stream.of(
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1920).maxHeight(1080).maxBitrate(5_000_000).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .sourceBitrate(5_000_000L)
            .build());
  }

  // A probe that names no container bitrate reports 0 (ADR 0050).
  @Test
  @DisplayName(
      "Should copy the video when the viewer sets a maximum bitrate and the source's bitrate is"
          + " unknown")
  void shouldCopyTheVideoWhenTheViewerSetsAMaximumBitrateAndTheSourcesBitrateIsUnknown() {
    assertCopiesTheVideo(
        SourceAndLimits.builder()
            .options(autoOptions().maxBitrate(4_000_000).build())
            .sourceBitrate(0L)
            .build());
  }

  private void assertCopiesTheVideo(SourceAndLimits sourceAndLimits) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().bitrate(sourceAndLimits.sourceBitrate()).build());

    var session =
        createSession(seedMediaFile().getId(), UUID.randomUUID(), sourceAndLimits.options());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoQuality.class,
      names = {"FULL_HD_1080P", "UHD_4K"})
  @DisplayName(
      "Should copy a portrait source when it fits the fixed quality's box turned to its"
          + " orientation")
  void shouldCopyAPortraitSourceWhenItFitsTheFixedQualitysBoxTurnedToItsOrientation(
      VideoQuality quality) {
    assertThat(portraitSessionCopiesVideo(StreamingOptions.builder().quality(quality).build()))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when it is larger than the fixed quality's box in either"
          + " orientation")
  void shouldEncodeAPortraitSourceWhenItIsLargerThanTheFixedQualitysBoxInEitherOrientation() {
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    assertThat(portraitSessionCopiesVideo(options)).isFalse();
  }

  // ADR 0050: a client's maximum width and height describe a window or a screen, which has an
  // orientation, so they are not turned with the picture.
  @Test
  @DisplayName(
      "Should copy a portrait source when it fits the viewer's maximum width and height as the"
          + " client gives them")
  void shouldCopyAPortraitSourceWhenItFitsTheViewersMaximumWidthAndHeightAsTheClientGivesThem() {
    var options = autoOptions().maxWidth(1080).maxHeight(1920).build();

    assertThat(portraitSessionCopiesVideo(options)).isTrue();
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when it fits the viewer's maximum width and height only"
          + " turned on their side")
  void shouldEncodeAPortraitSourceWhenItFitsTheViewersMaximumWidthAndHeightOnlyTurnedOnTheirSide() {
    var options = autoOptions().maxWidth(1920).maxHeight(1080).build();

    assertThat(portraitSessionCopiesVideo(options)).isFalse();
  }

  // Whether a session copies a 1080×1920 H.264 source for a player whose entry plays it.
  private boolean portraitSessionCopiesVideo(StreamingOptions options) {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 1920)).build());

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(options)
                    .capabilityDeclaration(landscapeHdDeclaration())
                    .build()));

    return session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  @Test
  @DisplayName(
      "Should copy the video in Original when the source exceeds every one of the viewer's limits")
  void shouldCopyTheVideoInOriginalWhenTheSourceExceedsEveryOneOfTheViewersLimits() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(40_000_000L).build());
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.ORIGINAL)
            .maxWidth(640)
            .maxHeight(360)
            .maxBitrate(4_000_000)
            .build();

    var attempt = accepted(logicalPlayback().start(logicalStart().options(options).build()));

    assertThat(attempt.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isTrue());
  }

  @ParameterizedTest
  @MethodSource("viewerLimitsThatRefuseTheDefaultSourcesCopy")
  @DisplayName(
      "Should copy a source that has no usable frame rate when the viewer's limits refuse its copy")
  void shouldCopyASourceThatHasNoUsableFrameRateWhenTheViewersLimitsRefuseItsCopy(
      StreamingOptions options) {
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(
            createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options));

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(accepted(outcome).getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  // The fixed quality's box, the maximum height and the maximum bitrate each refuse the copy of
  // the 1920×1080 source at 5 Mb/s.
  static Stream<StreamingOptions> viewerLimitsThatRefuseTheDefaultSourcesCopy() {
    return Stream.of(
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build(),
        autoOptions().maxHeight(720).build(),
        autoOptions().maxBitrate(1_000_000).build());
  }

  // ADR 0050: the 5 Mb/s source without a usable frame rate copies over a 1 Mb/s maximum, beside
  // which no audio step fits. A lower step would not bring the copy within the maximum, and would
  // turn the copied stereo AAC track into an encode, so the track stays a copy.
  @Test
  @DisplayName(
      "Should keep the session's audio beside a copy of a source without a usable frame rate when"
          + " no audio step fits the maximum bitrate")
  void
      shouldKeepTheSessionsAudioBesideACopyOfASourceWithoutAUsableFrameRateWhenNoAudioStepFitsTheMaximumBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            autoOptions().maxBitrate(1_000_000).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 128_000L);
  }

  @Test
  @DisplayName(
      "Should report transient capacity when the viewer's limits refuse a copy and every video"
          + " encoder is busy")
  void shouldReportTransientCapacityWhenTheViewersLimitsRefuseACopyAndEveryVideoEncoderIsBusy() {
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // The 49 Mb/s copy exceeds the maximum bitrate beside every audio step, and its 3840x1920
  // picture exceeds the 720p tier and each maximum. The declaration takes the HEVC copy but lists
  // only HEVC Main 10, which no encode forces, so the server has nothing to encode to.
  @ParameterizedTest(name = "{0}")
  @MethodSource("viewerLimitsThatTheWideUhdCopyExceeds")
  @DisplayName(
      "Should copy the video over the viewer's limits when the capability declaration accepts no"
          + " encode of the source")
  void shouldCopyTheVideoOverTheViewersLimitsWhenTheCapabilityDeclarationAcceptsNoEncodeOfTheSource(
      StreamingOptions options) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var session =
        accepted(createSessionDeclaring(hevcMain10OnlyDeclarationBuilder().build(), options));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 128_000L);
    assertThat(session.getVariants()).isEmpty();
  }

  static Stream<StreamingOptions> viewerLimitsThatTheWideUhdCopyExceeds() {
    return Stream.of(
        OVER_THE_MAXIMUM_BITRATE,
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build(),
        StreamingOptions.builder().quality(VideoQuality.AUTO).maxWidth(1920).build(),
        StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(1080).build());
  }

  @ParameterizedTest
  @CsvSource({"H264, h264", "AV1, av1"})
  @DisplayName(
      "Should encode the video when the source exceeds the viewer's limits and the capability"
          + " declaration accepts an encode of it beside the copy")
  void shouldEncodeTheVideoWhenTheSourceExceedsTheViewersLimitsAndTheDeclarationAcceptsAnEncode(
      ProbedCodecFamily encodedFamily, String expectedFamily) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, encodedFamily).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(expectedFamily);
  }

  // Without a connected worker no verified encoder is registered either.
  @Test
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when no worker"
          + " is connected")
  void shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenNoWorkerIsConnected() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setHealthy(false);
    transcodeExecutor.setEncodeSlots(Map.of());

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A worker with an H.264 encoder is connected again right after the server reads the verified
  // encoders, either after none was connected or after a momentary disconnect. The read describes
  // a moment without a connected worker, so it never admits a copy over the viewer's limits.
  @ParameterizedTest(name = "a worker was connected before the read: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when a worker"
          + " connects right after the server reads the verified encoders")
  void
      shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenAWorkerConnectsRightAfterTheVerifiedEncodersAreRead(
          boolean connectedBeforeTheRead) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.setHealthy(connectedBeforeTheRead);
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> transcodeExecutor.setHealthy(false), () -> transcodeExecutor.setHealthy(true));

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A worker with an AV1 encoder connects after the server reads the verified encoders but before
  // it reads the encoders with a free slot. An encoder with a free slot is verified, so the
  // server encodes in AV1 instead of copying over the viewer's limits.
  @Test
  @DisplayName(
      "Should encode the video instead of copying over the viewer's limits when a worker with an"
          + " accepted encoder connects right after the server reads the verified encoders")
  void
      shouldEncodeTheVideoInsteadOfCopyingOverTheViewersLimitsWhenAWorkerWithAnAcceptedEncoderConnectsRightAfterTheVerifiedEncodersAreRead() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {}, () -> transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264", "av1")));

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, AV1).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
  }

  // The only H.264-encoding worker leaves right after the verified encoders are read, beside one
  // without; that read refused the copy, so the session fails for capacity with a retryable answer,
  // not a refusal blaming the viewer's device.
  @Test
  @DisplayName(
      "Should report transient capacity instead of refusing the video format when the worker with"
          + " the accepted encoder leaves right after the server reads the verified encoders")
  void
      shouldReportTransientCapacityInsteadOfRefusingTheVideoFormatWhenTheWorkerWithTheAcceptedEncoderLeavesRightAfterTheVerifiedEncodersAreRead() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {}, () -> transcodeExecutor.setEncodeSlots(Map.of()));

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A busy worker's verified encoder counts, so the session waits for its slot instead of copying.
  // A free slot on an encoder for a codec that the declaration does not accept changes nothing.
  @ParameterizedTest(name = "{0}")
  @MethodSource("busyEncodersForACodecThatTheDeclarationAccepts")
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when the"
          + " encoder that the declaration accepts is busy")
  void shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenTheEncoderIsBusy(
      BusyEncoder busy) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodeSlots(busy.encodeSlots());

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, busy.acceptedEncode()).build(),
                OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  static Stream<BusyEncoder> busyEncodersForACodecThatTheDeclarationAccepts() {
    return Stream.of(
        BusyEncoder.builder().acceptedEncode(H264).encodeSlots(Map.of("h264", 0)).build(),
        BusyEncoder.builder().acceptedEncode(AV1).encodeSlots(Map.of("h264", 1, "av1", 0)).build());
  }

  @Builder
  record BusyEncoder(ProbedCodecFamily acceptedEncode, Map<String, Integer> encodeSlots) {}

  // Every worker image ships an H.264 and an AV1 encoder, so a connected worker without a verified
  // encoder for the codec that the declaration accepts is faulty, and no free slot would let the
  // server encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("connectedWorkersWithoutAnEncoderForTheAcceptedCodec")
  @DisplayName(
      "Should copy the video over the viewer's limits when no connected worker has a verified"
          + " encoder for a codec that the declaration accepts")
  void
      shouldCopyTheVideoOverTheViewersLimitsWhenNoConnectedWorkerHasAVerifiedEncoderForACodecThatTheDeclarationAccepts(
          UnverifiedEncode unverified) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(unverified.verifiedFamilies());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, unverified.acceptedEncode()).build(),
                OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
  }

  static Stream<UnverifiedEncode> connectedWorkersWithoutAnEncoderForTheAcceptedCodec() {
    return Stream.of(
        UnverifiedEncode.builder().acceptedEncode(AV1).verifiedFamilies(Set.of("h264")).build(),
        UnverifiedEncode.builder().acceptedEncode(H264).verifiedFamilies(Set.of("av1")).build(),
        UnverifiedEncode.builder().acceptedEncode(H264).verifiedFamilies(Set.of()).build());
  }

  @Builder
  record UnverifiedEncode(ProbedCodecFamily acceptedEncode, Set<String> verifiedFamilies) {}

  // An encode-only format attempt follows a copy that the client could not play, so it never falls
  // back to a copy, even over the viewer's limits with nothing to encode to.
  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsAndWorkersThatLeaveNothingToEncodeTo")
  @DisplayName(
      "Should refuse the video format instead of copying over the viewer's limits when the format"
          + " attempt requires an encode and the server has nothing to encode to")
  void
      shouldRefuseTheVideoFormatInsteadOfCopyingOverTheViewersLimitsWhenTheFormatAttemptRequiresAnEncodeAndTheServerHasNothingToEncodeTo(
          NothingToEncodeTo nothing) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(nothing.verifiedFamilies());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(OVER_THE_MAXIMUM_BITRATE)
                .capabilityDeclaration(
                    declarationBuilderFor(nothing.declaredVideo().toArray(ProbedCodecFamily[]::new))
                        .build())
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  static Stream<NothingToEncodeTo> declarationsAndWorkersThatLeaveNothingToEncodeTo() {
    return Stream.of(
        NothingToEncodeTo.builder()
            .declaredVideo(List.of(HEVC))
            .verifiedFamilies(Set.of("h264", "av1"))
            .build(),
        NothingToEncodeTo.builder()
            .declaredVideo(List.of(HEVC, AV1))
            .verifiedFamilies(Set.of("h264"))
            .build());
  }

  @Builder
  record NothingToEncodeTo(List<ProbedCodecFamily> declaredVideo, Set<String> verifiedFamilies) {}

  // A 1920x1 picture has no encoded size, so the H.264 entry accepts no encode that a worker runs.
  @Test
  @DisplayName(
      "Should copy the video over the viewer's limits when the worker encodes the source's picture"
          + " at no size")
  void shouldCopyTheVideoOverTheViewersLimitsWhenTheWorkerEncodesTheSourcesPictureAtNoSize() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().width(1920).height(1).build());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  // The Auto picture maximum of 1080 lines refuses the 3840x1920 copy, and the declaration accepts
  // no encode of it. The 4.5 Mb/s video beside the copied 384 kb/s AAC 5.1 track costs 4,884 kb/s,
  // which fits a maximum of exactly that much.
  @Test
  @DisplayName(
      "Should keep the copied audio beside a copy over the viewer's picture limits when the copy's"
          + " cost equals the maximum bitrate")
  void
      shouldKeepTheCopiedAudioBesideACopyOverTheViewersPictureLimitsWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session = createCopyOverThePictureLimitsWithAac51(4_884_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 6, 384_000L);
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, 4_884_000);
  }

  // Under a maximum below the copy's 4,884 kb/s the audio steps down as beside a copy within the
  // viewer's limits (ADR 0050): AAC 5.1 at 320 kb/s fits down to 4,820 kb/s, and AAC stereo at
  // 128 kb/s below that.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstAudioStepBesideACopyOverThePictureLimits")
  @DisplayName(
      "Should take the first audio step at which a copy over the viewer's picture limits fits the"
          + " maximum bitrate when the session's audio leaves it over the maximum")
  void
      shouldTakeTheFirstAudioStepAtWhichACopyOverTheViewersPictureLimitsFitsWhenTheSessionsAudioLeavesItOverTheMaximum(
          StepBesideCopyOverTheLimits expected) {
    var session = createCopyOverThePictureLimitsWithAac51(expected.maxBitrate());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("aac", expected.channels(), expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  static Stream<StepBesideCopyOverTheLimits>
      maximumsAndTheFirstAudioStepBesideACopyOverThePictureLimits() {
    var aac51 = StepBesideCopyOverTheLimits.builder().channels(6).bitrate(320_000L);
    var aacStereo = StepBesideCopyOverTheLimits.builder().channels(2).bitrate(128_000L);
    return Stream.of(
        aac51.maxBitrate(4_883_999).build(),
        aac51.maxBitrate(4_820_000).build(),
        aacStereo.maxBitrate(4_819_999).build());
  }

  @Builder
  record StepBesideCopyOverTheLimits(int maxBitrate, int channels, long bitrate) {}

  // At 1 Mb/s even the lowest audio step leaves the 4.5 Mb/s copy over the maximum. A lower step
  // would not bring it within the maximum, so the copied track stays (ADR 0050).
  @Test
  @DisplayName(
      "Should keep the session's audio beside a copy over the viewer's picture limits when no audio"
          + " step fits the maximum bitrate")
  void shouldKeepTheSessionsAudioBesideACopyOverTheViewersPictureLimitsWhenNoAudioStepFits() {
    var session = createCopyOverThePictureLimitsWithAac51(1_000_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 6, 384_000L);
  }

  // A 3840x1920 HEVC source with 4.5 Mb/s of video beside a 384 kb/s AAC 5.1 track, for a client
  // that accepts the HEVC copy and AAC up to 5.1 but no encode of the video, because it lists only
  // HEVC Main 10, under Auto's 1080-line maximum and the given maximum bitrate.
  private StreamSession createCopyOverThePictureLimitsWithAac51(int maxBitrate) {
    var probe = wideUhdHevcProbe().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(4_500_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(384_000L))
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        hevcMain10OnlyDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(6).build()))
            .build();
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxHeight(1080)
            .maxBitrate(maxBitrate)
            .build();

    return accepted(createSessionDeclaring(declaration, options));
  }

  // ADR 0013's third amendment and ADR 0036: an HDR10 copy reaches a client that declares PQ, and
  // its job carries the probed static values for the worker to write into hvcC.
  @Test
  @DisplayName(
      "Should copy a PQ source with its static HDR values and announce PQ when the client declares"
          + " PQ and a connected worker lists the planned output")
  void
      shouldCopyAPqSourceWithItsStaticHdrValuesAndAnnouncePqWhenTheClientDeclaresPqAndAConnectedWorkerListsThePlannedOutput() {
    probeResults.setDefaultProbe(hdr10HevcProbe());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of())
                .build()));

    var session =
        accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.dynamicRange().compatibleBase()).isEqualTo(CompatibleBase.PQ);
              assertThat(copy.masteringDisplay())
                  .contains(VideoPlaybackFactsFixture.MASTERING_DISPLAY);
              assertThat(copy.contentLightLevel())
                  .contains(VideoPlaybackFactsFixture.CONTENT_LIGHT_LEVEL);
            });
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains(",VIDEO-RANGE=PQ");
  }

  @Test
  @DisplayName(
      "Should encode a PQ source when the client declares PQ and no connected worker lists the"
          + " planned output")
  void shouldEncodeAPqSourceWhenTheClientDeclaresPqAndNoConnectedWorkerListsThePlannedOutput() {
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .doesNotContain("VIDEO-RANGE");
  }

  // ADR 0036: the job of a copy for a client that declares PQ without HDR10+ lists the strip.
  @Test
  @DisplayName(
      "Should start a copy that strips HDR10+ when the client declares PQ without HDR10+ and a"
          + " connected worker strips it")
  void
      shouldStartACopyThatStripsHdr10PlusWhenTheClientDeclaresPqWithoutHdr10PlusAndAConnectedWorkerStripsIt() {
    probeResults.setDefaultProbe(hdr10HevcProbe(Presence.PRESENT));
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_HDR10_PLUS))
                .build()));

    accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.bitstreamRewrites())
                  .containsExactly(BitstreamRewrite.STRIP_HDR10_PLUS);
              assertThat(copy.dynamicRange().hdr10Plus()).isEqualTo(Presence.ABSENT);
            });
  }

  // ADR 0013: a client that declares profile 8.1 at the copy's level gets the copy that keeps Dolby
  // Vision, its job carries the record that the playlist describes, and the playlist announces the
  // Dolby Vision beside the base's CODECS.
  @Test
  @DisplayName(
      "Should copy a profile 8.1 source with its Dolby Vision and announce it when the client"
          + " declares profile 8.1")
  void shouldCopyAProfile81SourceWithItsDolbyVisionAndAnnounceItWhenTheClientDeclaresProfile81() {
    probeResults.setDefaultProbe(profile81HevcProbe());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                .build()));

    var session =
        accepted(
            createSessionDeclaring(profile81Declaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.bitstreamRewrites())
                  .containsExactly(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
              assertThat(copy.dolbyVisionOutput())
                  .contains(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_8_1, 6));
            });
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains("CODECS=\"hvc1.2.4.L150.90,")
        .contains(",VIDEO-RANGE=PQ")
        .contains(",SUPPLEMENTAL-CODECS=\"dvh1.08.06/db1p\"");
  }

  // The HDR10 source below with a profile 8.1 record at level 6.
  private static MediaProbe profile81HevcProbe() {
    return hevcMain10Probe(
        new VideoDynamicRange(
            CompatibleBase.PQ,
            Presence.ABSENT,
            new DolbyVision.Present(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(8))
                        .level(OptionalInt.of(6))
                        .baseLayerCompatibilityId(OptionalInt.of(1))
                        .baseLayer(true)
                        .rpu(true)
                        .build()),
                Presence.PRESENT)));
  }

  // HEVC with a PQ base and Dolby Vision profile 8.1 beside H.264, and stereo AAC.
  private static ClientCapabilityDeclaration profile81Declaration() {
    return declarationBuilderFor(H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                    .dolbyVisionProfiles(
                        List.of(
                            DolbyVisionProfileCapability.builder()
                                .profile(DolbyVisionProfile.PROFILE_8_1)
                                .maxLevel(6)
                                .build()))
                    .build()))
        .build();
  }

  // HEVC with a PQ base beside H.264, and stereo AAC.
  private static ClientCapabilityDeclaration pqDeclaration() {
    return declarationBuilderFor(H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                    .build()))
        .build();
  }

  // A 3840x1920 HEVC source at 49 Mb/s whose keyframes open every interval, beside a copyable
  // stereo AAC track, and an HEVC entry listing only Main 10: no encode forces Main 10, so the
  // entry takes an HEVC copy whose probe names no codec profile, but no encode.
  private static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      hevcMain10OnlyDeclarationBuilder() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                hevcEntryBuilder()
                    .codecProfiles(
                        List.of(
                            VideoCodecProfileCapability.builder()
                                .profile(VideoCodecProfile.HEVC_MAIN_10)
                                .maxLevel(51)
                                .build()))
                    .build()));
  }

  // An HEVC entry that applies only to direct play, so no HLS copy or encode fits it.
  private static ClientCapabilityDeclaration directPlayOnlyHevcDeclaration() {
    return defaultDeclarationBuilder()
        .video(List.of(hevcEntryBuilder().hls(false).build()))
        .build();
  }

  private static MediaProbe.MediaProbeBuilder wideUhdHevcProbe() {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .width(3840)
        .height(1920)
        .bitrate(49_000_000L)
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
                    .codecString(Optional.of("hvc1.1.6.L150.90"))
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .build()));
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionDeclaring(
      ClientCapabilityDeclaration declaration, StreamingOptions options) {
    return service.createSession(
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(options)
            .capabilityDeclaration(declaration)
            .build());
  }

  @Test
  @DisplayName(
      "Should encode a portrait source at its full size when the capability entry's maximum fits"
          + " it turned on its side")
  void
      shouldEncodeAPortraitSourceAtItsFullSizeWhenTheCapabilityEntrysMaximumFitsItTurnedOnItsSide() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1080).height(1920).build());

    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
                .capabilityDeclaration(landscapeHdDeclaration())
                .build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1080);
          assertThat(request.height()).isEqualTo(1920);
        });
  }

  private PlaybackFormatAttempt startPlayback(
      VideoQuality quality, ClientCapabilityDeclaration declaration) {
    var result =
        logicalPlayback()
            .start(
                logicalStart()
                    .options(StreamingOptions.builder().quality(quality).build())
                    .capabilityDeclaration(declaration)
                    .build());
    return accepted(result).currentFormatAttempt();
  }

  // An 8-bit SDR H.264 High profile source at 3840×2160 and 60 fps that probe version 5 described.
  private static MediaProbe.MediaProbeBuilder probeVersion5UhdAt60() {
    return defaultProbeBuilder()
        .width(3840)
        .height(2160)
        .framerate(OptionalDouble.of(60))
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(60, 1)))
                    .videoProperties(
                        Optional.of(
                            VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                                .codecLevel(OptionalInt.of(52))
                                .build()))
                    .build()));
  }

  @Test
  @DisplayName(
      "Should cap Auto's variants at the largest size the only entry accepts when the source is"
          + " larger")
  void shouldCapAutosVariantsAtTheLargestSizeTheOnlyEntryAcceptsWhenTheSourceIsLarger() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());

    var session = createSession(seedMediaFile().getId(), hdAt30Declaration());

    assertThat(session.getVariants())
        .extracting(
            QualityVariant::label,
            QualityVariant::width,
            QualityVariant::height,
            QualityVariant::videoBitrate)
        .containsExactlyInAnyOrder(
            tuple("720p", 1280, 720, 3_000_000L),
            tuple("480p", 854, 480, 1_500_000L),
            tuple("360p", 640, 360, 800_000L));
  }

  @Test
  @DisplayName(
      "Should encode a fixed quality at the largest size the only entry accepts when the source is"
          + " larger")
  void shouldEncodeAFixedQualityAtTheLargestSizeTheOnlyEntryAcceptsWhenTheSourceIsLarger() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .capabilityDeclaration(hdAt30Declaration())
            .build();

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1280);
          assertThat(request.height()).isEqualTo(720);
        });
    assertThat(playlist).contains(",RESOLUTION=1280x720,");
  }

  @Test
  @DisplayName(
      "Should encode a 60 fps source at 30 fps in the job and the playlist when the only entry"
          + " allows 30 fps")
  void shouldEncodeA60FpsSourceAt30FpsInTheJobAndThePlaylistWhenTheOnlyEntryAllows30Fps() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());

    var session = createSession(seedMediaFile().getId(), hdAt30Declaration());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getVariants())
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(30, 1));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.outputFrameRate()).contains(new Fraction(30, 1));
          assertThat(request.videoEncodeDecision().orElseThrow().level()).isLessThanOrEqualTo(31);
        });
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",FRAME-RATE=30.000"));
  }

  @Test
  @DisplayName(
      "Should reject the stream session when only dividing the frame rate below 10 fps fits the"
          + " entry")
  void shouldRejectTheStreamSessionWhenOnlyDividingTheFrameRateBelow10FpsFitsTheEntry() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder().video(List.of(h264EntryBuilder().maxFrameRate(0.1).build()));

    var result = service.createSession(createCommandDeclaring(declaration.build()));

    assertThat(result)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should encode each Auto variant in the entry that keeps its frame rate when two entries"
          + " trade size for frame rate")
  void
      shouldEncodeEachAutoVariantInTheEntryThatKeepsItsFrameRateWhenTwoEntriesTradeSizeForFrameRate() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1280).maxHeight(720).maxFrameRate(60).build()))
            .build();

    var session = createSession(seedMediaFile().getId(), declaration);

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::frameRate)
        .containsExactlyInAnyOrder(
            tuple("720p", new Fraction(60, 1)),
            tuple("480p", new Fraction(60, 1)),
            tuple("360p", new Fraction(60, 1)));
  }

  @Test
  @DisplayName(
      "Should encode a fixed quality at the smaller picture that keeps the frame rate when two"
          + " entries trade size for frame rate")
  void
      shouldEncodeAFixedQualityAtTheSmallerPictureThatKeepsTheFrameRateWhenTwoEntriesTradeSizeForFrameRate() {
    probeResults.setDefaultProbe(
        probeAt(new Fraction(60, 1)).videoCodec("hevc").width(3840).height(2160).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(3840).maxHeight(2160).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
            .build();
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .capabilityDeclaration(declaration)
            .build();

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1920);
          assertThat(request.height()).isEqualTo(1080);
          assertThat(request.outputFrameRate()).contains(new Fraction(60, 1));
        });
    assertThat(playlist).contains(",RESOLUTION=1920x1080,").contains(",FRAME-RATE=60.000");
  }

  @Test
  @DisplayName(
      "Should keep the source's frame rate when the entry that allows it accepts the largest"
          + " picture after the encoder rounds its width")
  void
      shouldKeepTheSourcesFrameRateWhenTheEntryThatAllowsItAcceptsTheLargestPictureAfterRounding() {
    probeResults.setDefaultProbe(
        probeAt(new Fraction(30, 1)).videoCodec("hevc").width(1080).height(1920).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(1000).maxHeight(1920).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1002).maxHeight(1778).maxFrameRate(15).build()))
            .build();

    var attempt = startPlayback(VideoQuality.FULL_HD_1080P, declaration);

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getVariants())
                    .extracting(
                        QualityVariant::width, QualityVariant::height, QualityVariant::frameRate)
                    .containsExactly(tuple(1000, 1778, new Fraction(30, 1))));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.outputFrameRate()).contains(new Fraction(30, 1)));
  }

  @Test
  @DisplayName(
      "Should encode H.264 at the source's frame rate when the client's AV1 entry allows only half"
          + " of it")
  void shouldEncodeH264AtTheSourcesFrameRateWhenTheClientsAv1EntryAllowsOnlyHalfOfIt() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    av1EntryBuilder().maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
            .build();

    var session = createSession(seedMediaFile().getId(), declaration);

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request -> assertThat(request.outputFrameRate()).contains(new Fraction(60, 1)));
  }

  // A player that plays H.264 High up to level 3.1 at 1280×720 and 30 fps.
  private static ClientCapabilityDeclaration hdAt30Declaration() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                h264EntryBuilder()
                    .maxWidth(1280)
                    .maxHeight(720)
                    .maxFrameRate(30)
                    .codecProfiles(
                        List.of(
                            VideoCodecProfileCapability.builder()
                                .profile(VideoCodecProfile.H264_HIGH)
                                .maxLevel(31)
                                .build()))
                    .build()))
        .build();
  }

  // The default 1920×1080 source whose frame-rate rule chose this output frame rate.
  private static MediaProbe.MediaProbeBuilder probeAt(Fraction rate) {
    return defaultProbeBuilder()
        .framerate(OptionalDouble.of(rate.toDouble()))
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(rate))
                    .build()));
  }

  // A player that plays H.264 at 3840×2160 up to 30 fps and at 1920×1080 up to 60 fps.
  private static ClientCapabilityDeclaration uhdAt30AndHdAt60Declaration() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                h264EntryBuilder().maxWidth(3840).maxHeight(2160).maxFrameRate(30).build(),
                h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
        .build();
  }

  // ADR 0052: Original encodes a source that no capability entry copies, on Auto's ladder, and the
  // playback session plays it in Auto.
  @Test
  @DisplayName(
      "Should start Original with an encode on Auto's ladder when the source cannot be copied")
  void shouldStartOriginalWithAnEncodeOnAutosLadderWhenTheSourceCannotBeCopied() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());

    var snapshot =
        accepted(
            logicalPlayback()
                .start(
                    logicalStart()
                        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
                        .build()));

    assertThatOriginalStartedWithAnEncodeInAuto(snapshot);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(ready.session().getVariants()).hasSizeGreaterThan(1));
  }

  private void assertThatOriginalStartedWithAnEncodeInAuto(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.STARTED_WITH_ENCODE);
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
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
    return PlaybackSessionService.builder()
        .eventPublisher(_ -> {})
        .streamingService(service)
        .authorityGate(authorityGate)
        .executor(Runnable::run)
        .maximumFormatAttempts(2)
        .build();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return StartPlaybackSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(seedMediaFile().getId())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(defaultOptions())
        .capabilityDeclaration(defaultDeclarationBuilder().build())
        .networkRoute(NetworkRoute.INTERNET);
  }

  private MediaFile seedMediaFile() {
    var file =
        MediaFile.builder()
            .filepathUri("file:///media/movies/test.mkv")
            .filename("test.mkv")
            .status(MediaFileStatus.MATCHED)
            .size(1_000_000L)
            .build();
    return mediaFileRepository.save(file);
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return accepted(
        service.createSession(createStreamSessionCommand(mediaFileId, profileId, options)));
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(mediaFileId, UUID.randomUUID())
                .capabilityDeclaration(declaration)
                .build()));
  }

  private CreateStreamSessionCommand createCommandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .capabilityDeclaration(declaration)
        .build();
  }

  // A 29.97 fps H.264 outcome that meets the copy rule apart from its field order.
  private static ProbeOutcome.Success outcomeWithFieldOrder(FieldOrder fieldOrder) {
    return outcomeWithFrameRateRule(
        VideoPlaybackFactsFixture.interlacedRateRule(new Fraction(30_000, 1_001), fieldOrder));
  }

  private static ProbeOutcome.Success outcomeWithFrameRateRule(FrameRateRule rule) {
    return ProbeFixture.completeProbeBuilder(
            defaultProbeBuilder().framerate(OptionalDouble.of(29.97)).build())
        .chosenVideoStream(Optional.of(new ChosenVideoStream(0, rule)))
        .build();
  }

  private CreateStreamSessionCommand interlacedSourceCommand(VideoQuality quality) {
    return createStreamSessionCommand(
        seedMediaFile().getId(),
        UUID.randomUUID(),
        StreamingOptions.builder().quality(quality).build());
  }

  private Optional<StreamSession> accessSession(StreamSession session) {
    return service.accessSession(playbackRequest(session)).granted();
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
  @DisplayName(
      "Should encode H.264 and start no AV1 job when the client declares AV1 and no worker-verified"
          + " encoder encodes AV1")
  void shouldEncodeH264AndStartNoAv1JobWhenClientDeclaresAv1AndNoWorkerVerifiedEncoderEncodesAv1() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    var file = seedMediaFile();
    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .containsOnly("h264");
  }

  @ParameterizedTest(name = "encodable {0}")
  @CsvSource(
      delimiter = '|',
      value = {"h264", "h264,hevc"})
  @DisplayName("Should reject the session when no worker encoder supports the client's only codec")
  void shouldRejectTheSessionWhenNoWorkerEncoderSupportsTheClientsOnlyCodec(
      String encodableFamilies) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(
        Stream.of(encodableFamilies.split(",")).collect(Collectors.toSet()));
    var file = seedMediaFile();
    var command =
        createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build())
            .capabilityDeclaration(declarationBuilderFor(AV1).build())
            .build();

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should encode AV1 with the whole ladder when one hardware AV1 encode slot is free and"
          + " workers that encode only H.264 have more")
  void
      shouldEncodeAv1WithTheWholeLadderWhenOneHardwareAv1EncodeSlotIsFreeAndWorkersThatEncodeOnlyH264HaveMore() {
    transcodeExecutor.setAvailableSlots(4);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 3, "av1", 1));
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(session.getVariants()).hasSize(4);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo("av1");
  }

  @Test
  @DisplayName(
      "Should encode H.264 when every worker that encodes the declared AV1 has no free slot")
  void shouldEncodeH264WhenEveryWorkerThatEncodesTheDeclaredAv1HasNoFreeSlot() {
    transcodeExecutor.setAvailableSlots(3);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 3, "av1", 0));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(session.getVariants()).hasSizeGreaterThan(1);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo("h264");
  }

  // A software AV1 encoder falls behind real time on a large source, while H.264 keeps up.
  @ParameterizedTest(name = "hardware encoders for {0}")
  @ArgumentsSource(HardwareEncodedFamiliesAndExpectedEncode.class)
  @DisplayName(
      "Should encode AV1 for a client that declares AV1 and H.264 only when a worker with a free"
          + " slot encodes AV1 in hardware")
  void
      shouldEncodeAv1ForAClientThatDeclaresAv1AndH264OnlyWhenAWorkerWithAFreeSlotEncodesAv1InHardware(
          Set<String> hardwareEncodedFamilies, String expectedCodecFamily) {
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(hardwareEncodedFamilies);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3840).height(2160).build());

    var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(expectedCodecFamily);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo(expectedCodecFamily);
  }

  // libx265 costs more CPU than libx264, so only a hardware HEVC encoder moves a client that
  // declares HEVC and H.264 off H.264 (ADR 0009). The worker advertises its encoders.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hevcWorkerEncodersAndExpectedEncode")
  @DisplayName(
      "Should encode HEVC for a client that declares HEVC and H.264 only when a worker advertises a"
          + " hardware HEVC encoder")
  void
      shouldEncodeHevcForAClientThatDeclaresHevcAndH264OnlyWhenAWorkerAdvertisesAHardwareHevcEncoder(
          String scenario, List<WorkerVerifiedEncoder> encoders, String expectedCodecString) {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, encoders);
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("mpeg2video").build());

    createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC, H264).build());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(
            TranscodeRequest::variantLabel,
            request -> request.videoEncodeDecision().orElseThrow().codecString())
        .containsExactly("480p", expectedCodecString);
  }

  // The first variant, 854x480 at 23.976 fps, needs H.265 level 3 and H.264 level 3.
  static Stream<Arguments> hevcWorkerEncodersAndExpectedEncode() {
    return Stream.of(
        Arguments.of("hevc_nvenc and libx264", List.of(hevcNvenc(), libx264()), "hvc1.1.6.L90.90"),
        Arguments.of("libx265 and libx264", List.of(libx265(), libx264()), "avc1.64001E"));
  }

  @Test
  @DisplayName(
      "Should encode HEVC with libx265 when the client declares only HEVC and cannot play the"
          + " source")
  void shouldEncodeHevcWithLibx265WhenTheClientDeclaresOnlyHevcAndCannotPlayTheSource() {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(), libx265()));
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("h264").build());

    var session = createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());

    assertThat(session.getTranscodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.HEVC_MAIN);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(
            TranscodeRequest::variantLabel,
            request -> request.videoEncodeDecision().orElseThrow().codecString())
        .containsExactly("480p", "hvc1.1.6.L90.90");
  }

  @Test
  @DisplayName(
      "Should reject the session for lack of capacity when only workers that cannot encode H.264"
          + " have free slots")
  void shouldRejectTheSessionForLackOfCapacityWhenOnlyWorkersThatCannotEncodeH264HaveFreeSlots() {
    transcodeExecutor.setAvailableSlots(2);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0, "av1", 2));
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var outcome =
        service.createSession(createStreamSessionCommand(file.getId(), UUID.randomUUID(), options));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
  }

  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when a busy encoder's family fits no"
          + " entry")
  void shouldRejectTheSessionAsHavingNoEligibleFormatWhenABusyEncodersFamilyFitsNoEntry() {
    transcodeExecutor.setAvailableSlots(2);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().compatibleBases(List.of(CompatibleBase.PQ)).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should downmix stereo audio to mono when the client supports only one channel")
  void shouldDownmixStereoAudioToMonoWhenTheClientSupportsOnlyOneChannel() {
    probeResults.setDefaultProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build());
    var file = seedMediaFile();
    var declaration =
        declarationBuilderFor(AV1).audio(List.of(aacEntryBuilder().maxChannels(1).build())).build();

    var session = createSession(file.getId(), declaration);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    var audio = session.getTranscodeDecision().audioDecision();
    assertThat(audio.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(audio.codec()).isEqualTo("aac");
    assertThat(audio.channels()).isEqualTo(1);
    assertThat(audio.bitrate()).isEqualTo(96_000L);
  }

  @Test
  @DisplayName("Should encode E-AC-3 as 5.1 when the source and the client have more channels")
  void shouldEncodeEac3As51WhenTheSourceAndTheClientHaveMoreChannels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().audioCodec("dts").audioChannels(OptionalInt.of(8)).build()));
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.codec()).isEqualTo("eac3");
    assertThat(decision.channels()).isEqualTo(6);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist).contains("CHANNELS=\"6\"");
  }

  @ParameterizedTest(name = "{0} source channels")
  @ValueSource(ints = {3, 4})
  @DisplayName(
      "Should encode the audio to stereo when the source has more channels than the client plays")
  void shouldEncodeTheAudioToStereoWhenTheSourceHasMoreChannelsThanTheClientPlays(
      int sourceChannels) {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().audioChannels(OptionalInt.of(sourceChannels)).build()));
    var file = seedMediaFile();
    var session = createSession(file.getId(), defaultDeclarationBuilder().build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.channels()).isEqualTo(2);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist).contains("CHANNELS=\"2\"");
  }

  @Test
  @DisplayName(
      "Should announce stereo for a copied audio track when the probe reports zero channels")
  void shouldAnnounceStereoForACopiedAudioTrackWhenTheProbeReportsZeroChannels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(0)).build()));
    var file = seedMediaFile();
    var session = createSession(file.getId(), defaultDeclarationBuilder().build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.COPY);
    assertThat(decision.channels()).isEqualTo(2);
    assertThat(playlist).contains("CHANNELS=\"2\"").doesNotContain("CHANNELS=\"0\"");
  }

  @ParameterizedTest(name = "{0}, encodeVideo={1}")
  @MethodSource("copiedAudioCodecs")
  @DisplayName(
      "Should advertise the copied audio codec in the playlist when the client supports the source"
          + " audio codec")
  void shouldAdvertiseCopiedAudioCodecInPlaylistWhenClientSupportsSourceAudioCodec(
      CopiedAudio copied, boolean encodeVideo) {
    var probe =
        ProbeFixture.completeProbe(
            defaultProbeBuilder()
                .videoCodec(encodeVideo ? "hevc" : "h264")
                .audioCodec(copied.probedCodec())
                .build());
    var audio =
        StreamInfo.builder()
            .index(1)
            .codecType("audio")
            .codec(Optional.of(copied.probedCodec()))
            .codecString(Optional.of(copied.codecString()))
            .channels(OptionalInt.of(2))
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(
                List.of(
                    probe.streams().getFirst(),
                    audio,
                    ProbeFixture.audioStreamBuilder("aac").index(2).build()))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .streamTitlesOmitted(probe.streamTitlesOmitted())
            .build());
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), audioEntryBuilder(copied.declared()).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(encodeVideo ? TranscodeMode.VIDEO_TRANSCODE : TranscodeMode.REMUX);
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains("," + copied.codecString() + "\""));
  }

  // The codec name that the probe stores and the codec string that the copy's playlist carries.
  static Stream<Arguments> copiedAudioCodecs() {
    var codecs =
        List.of(
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.2").build(),
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.5").build(),
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.29").build(),
            copiedAudio(AudioCodec.AC3).probedCodec("ac3").codecString("ac-3").build(),
            copiedAudio(AudioCodec.EAC3).probedCodec("eac3").codecString("ec-3").build(),
            copiedAudio(AudioCodec.FLAC).probedCodec("flac").codecString("fLaC").build(),
            copiedAudio(AudioCodec.OPUS).probedCodec("opus").codecString("Opus").build(),
            copiedAudio(AudioCodec.ALAC).probedCodec("alac").codecString("alac").build());
    return Stream.of(false, true)
        .flatMap(encodeVideo -> codecs.stream().map(codec -> Arguments.of(codec, encodeVideo)));
  }

  private static CopiedAudio.CopiedAudioBuilder copiedAudio(AudioCodec declared) {
    return CopiedAudio.builder().declared(declared);
  }

  @Builder
  record CopiedAudio(AudioCodec declared, String probedCodec, String codecString) {}

  @ParameterizedTest(name = "{0}, encodeVideo={1}")
  @CsvSource({
    "mp4a.40.1, false",
    "mp4a.40.3, false",
    "mp4a.40.4, false",
    "mp4a.40.99, false",
    "mp4a.40.1, true",
    "mp4a.40.3, true",
    "mp4a.40.4, true",
    "mp4a.40.99, true"
  })
  @DisplayName("Should encode audio when its AAC object type is outside the plain AAC declaration")
  void shouldEncodeAudioWhenItsAacObjectTypeIsOutsideThePlainAacDeclaration(
      String sourceCodecString, boolean encodeVideo) {
    var probe =
        ProbeFixture.completeProbe(
            defaultProbeBuilder().videoCodec(encodeVideo ? "hevc" : "h264").build());
    var audio =
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .codecString(Optional.of(sourceCodecString))
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(List.of(probe.streams().getFirst(), audio))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .build());
    var file = seedMediaFile();
    var options = StreamingOptions.builder().build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.codec()).isEqualTo("aac");
    assertThat(decision.hlsCodecString()).isEqualTo("mp4a.40.2");
    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(encodeVideo ? TranscodeMode.FULL_TRANSCODE : TranscodeMode.AUDIO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",mp4a.40.2\""));
  }

  @Test
  @DisplayName(
      "Should encode the first audio stream when its stored codec string is absent and a later"
          + " stream has one")
  void shouldEncodeTheFirstAudioStreamWhenItsStoredCodecStringIsAbsentAndALaterStreamHasOne() {
    var probe = ProbeFixture.completeProbe(defaultProbeBuilder().build());
    var firstAudio =
        ProbeFixture.audioStreamBuilder("ac3")
            .index(1)
            .channels(OptionalInt.of(6))
            .codecString(Optional.empty())
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(
                List.of(
                    probe.streams().getFirst(),
                    firstAudio,
                    ProbeFixture.audioStreamBuilder("ac3").index(2).build()))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .streamTitlesOmitted(probe.streamTitlesOmitted())
            .build());
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().codec()).isEqualTo("eac3");
    assertThat(playlist).contains("CODECS=\"avc1.640028,ec-3\"");
  }

  @ParameterizedTest
  @CsvSource({"h264, 60", "h264, 23.976", "av1, 60", "av1, 29.97"})
  @DisplayName(
      "Should advertise the codec string that the started encode forces when the session encodes a"
          + " ladder")
  void shouldAdvertiseTheCodecStringThatTheStartedEncodeForcesWhenTheSessionEncodesALadder(
      String videoCodecFamily, double frameRate) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").framerate(OptionalDouble.of(frameRate)).build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of(videoCodecFamily));
    var file = seedMediaFile();
    var declaration =
        declarationBuilderFor(ProbedCodecFamily.fromProbedName(videoCodecFamily)).build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token")
            .lines()
            .toList();
    var started = transcodeExecutor.getStartedRequests().getFirst();
    var codecString = started.videoEncodeDecision().orElseThrow().codecString();

    assertThat(session.getVariants()).hasSizeGreaterThan(1);
    assertThat(
            playlist.get(
                playlist.indexOf(
                        started.variantLabel() + "/stream.m3u8?" + streamUrlQuery(session, "token"))
                    - 1))
        .contains("CODECS=\"" + codecString + ",");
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

  private static MediaProbe directPlayableProbe() {
    return directPlayableProbeBuilder().build();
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

  private static MediaProbe.MediaProbeBuilder probeWithAudioEnd(Optional<Duration> end) {
    return defaultProbeBuilder()
        .duration(Duration.ofSeconds(26))
        .keyframes(keyframesAtMillis(0, 6_500, 13_000, 19_500))
        .streams(
            List.of(
                ProbeFixture.videoStreamBuilder(defaultProbeBuilder().build())
                    .endTime(Optional.of(Duration.ofSeconds(26)))
                    .build(),
                StreamInfo.builder()
                    .index(1)
                    .codecType("audio")
                    .codec(Optional.of("aac"))
                    .codecString(Optional.of("mp4a.40.2"))
                    .channels(OptionalInt.of(2))
                    .sampleRate(OptionalInt.of(48_000))
                    .endTime(end)
                    .build()));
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

  // Several server instances send encodes to the same workers, so only a worker counts them.
  @Test
  @DisplayName(
      "Should start every stream session that encodes the video when the workers have free slots"
          + " for each")
  void shouldStartEveryStreamSessionThatEncodesTheVideoWhenTheWorkersHaveFreeSlotsForEach() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var options = StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    var sessions =
        IntStream.range(0, 9)
            .mapToObj(_ -> createSession(seedMediaFile().getId(), UUID.randomUUID(), options))
            .toList();

    assertThat(sessions)
        .hasSize(9)
        .allSatisfy(session ->
            assertThat(
                    transcodeExecutor.isRunning(
                        session.getRegistration(), StreamSession.defaultVariant()))
                .isTrue());
  }

  @Test
  @DisplayName("Should start a remux when every worker slot holds an encode")
  void shouldStartARemuxWhenEveryWorkerSlotHoldsAnEncode() {
    transcodeExecutor.limitJobSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    createSession(
        seedMediaFile().getId(),
        UUID.randomUUID(),
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build());
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).build());

    var remux = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(remux.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.isRunning(remux.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName("Should reject remux session creation when no worker can run the copy")
  void shouldRejectRemuxSessionCreationWhenNoWorkerCanRunTheCopy() {
    var file = seedMediaFile();
    transcodeExecutor.setExecutionTargets(List.of());
    var command =
        CreateStreamSessionCommand.builder()
            .playbackSessionId(UUID.randomUUID())
            .registration(StreamSessionRegistration.forNewStreamSession())
            .mediaFileId(file.getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(StreamingOptions.builder().build())
            .capabilityDeclaration(defaultDeclarationBuilder().build())
            .networkRoute(NetworkRoute.INTERNET)
            .build();

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getRunningCount()).isZero();
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
  }

  @Test
  @DisplayName(
      "Should count a missing worker instead of a missing slot when the only worker leaves before"
          + " a copy of the video starts")
  void shouldCountAMissingWorkerInsteadOfAMissingSlotWhenTheOnlyWorkerLeavesBeforeACopyStarts() {
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {},
        () -> {
          transcodeExecutor.setHealthy(false);
          transcodeExecutor.setExecutionTargets(List.of());
        });

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should count a missing worker instead of a busy encoder when the only worker leaves after"
          + " the server found room on it for an encode")
  void shouldCountAMissingWorkerInsteadOfABusyEncoderWhenTheOnlyWorkerLeavesAfterItHadRoom() {
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    transcodeExecutor.runBeforeNextDecisionEncoderRead(() -> {
      transcodeExecutor.setHealthy(false);
      transcodeExecutor.setExecutionTargets(List.of());
    });

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should transcode video when video codec is incompatible")
  void shouldTranscodeVideoWhenVideoCodecIsIncompatible() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(90))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());

    var file = seedMediaFile();
    var options = StreamingOptions.builder().build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
  }

  @Test
  @DisplayName(
      "Should advertise the rotated size and its level when a session encodes an upright phone"
          + " recording")
  void shouldAdvertiseTheRotatedSizeAndItsLevelWhenASessionEncodesAnUprightPhoneRecording() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .framerate(OptionalDouble.of(60))
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .codecString(Optional.of("hvc1.1.6.L120.90"))
                        .rotationDegrees(OptionalInt.of(-90))
                        .build()))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t")
            .lines()
            .toList();

    // The 1080p tier's box turns with the picture. The 360p tier's 360x640 at 60 fps needs 55,200
    // macroblocks per second: H.264 level 3.1.
    assertThat(
            playlist.get(playlist.indexOf("1080p/stream.m3u8?" + streamUrlQuery(session, "t")) - 1))
        .contains("RESOLUTION=1080x1920,")
        .contains("CODECS=\"avc1.64002A,")
        .contains("FRAME-RATE=60.000");
    assertThat(
            playlist.get(playlist.indexOf("360p/stream.m3u8?" + streamUrlQuery(session, "t")) - 1))
        .contains("RESOLUTION=360x640,")
        .contains("CODECS=\"avc1.64001F,");
  }

  @Test
  @DisplayName(
      "Should offer the 1080p tier at the source's size when a wide film is shorter than 1080"
          + " lines")
  void shouldOfferThe1080pTierAtTheSourcesSizeWhenAWideFilmIsShorterThan1080Lines() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1920).height(800).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .contains(tuple("1080p", 1920, 800));
  }

  @Test
  @DisplayName(
      "Should label a variant by its shorter side when a capability entry shrinks it short of its"
          + " tier's box")
  void shouldLabelAVariantByItsShorterSideWhenACapabilityEntryShrinksItShortOfItsTiersBox() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(1600).maxHeight(900).build()))
            .build();

    var session = accepted(service.createSession(createCommandDeclaring(declaration)));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("900p", 1600, 900),
            tuple("720p", 1280, 720),
            tuple("480p", 854, 480),
            tuple("360p", 640, 360));
    assertThat(playlist).contains("900p/stream.m3u8?").doesNotContain("1080p/");
  }

  @Test
  @DisplayName(
      "Should label the only variant by its shorter side when the source is smaller than the 360p"
          + " box")
  void shouldLabelTheOnlyVariantByItsShorterSideWhenTheSourceIsSmallerThanThe360pBox() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(320).height(180).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactly(tuple("180p", 320, 180));
  }

  // A 1.85:1 source in a 2048×1080 entry: the 1440p tier shrinks to 1998×1080, whose shorter side
  // names the 1080p tier's label.
  @Test
  @DisplayName(
      "Should drop a variant labelled by its shorter side when another variant's tier has the same"
          + " label")
  void shouldDropAVariantLabelledByItsShorterSideWhenAnotherVariantsTierHasTheSameLabel() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3996).height(2160).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(2048).maxHeight(1080).build()))
            .build();

    var session = accepted(service.createSession(createCommandDeclaring(declaration)));

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("1080p", 1920, 1038),
            tuple("720p", 1280, 692),
            tuple("480p", 854, 462),
            tuple("360p", 640, 346));
  }

  @Test
  @DisplayName(
      "Should offer the 2160p and 1440p tiers when the source and the capability entry allow 4K")
  void shouldOfferThe2160pAnd1440pTiersWhenTheSourceAndTheCapabilityEntryAllow4K() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3840).height(2160).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("2160p", 3840, 2160),
            tuple("1440p", 2560, 1440),
            tuple("1080p", 1920, 1080),
            tuple("720p", 1280, 720),
            tuple("480p", 854, 480),
            tuple("360p", 640, 360));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("codecFamiliesAndTheirLargestTiersBitrates")
  @DisplayName(
      "Should give the 2160p and 1440p tiers a codec family's nominal bitrates when the encode uses"
          + " that family")
  void shouldGiveThe2160pAnd1440pTiersACodecFamilysNominalBitratesWhenTheEncodeUsesThatFamily(
      FamilyBitrates family) {
    transcodeExecutor.setEncodeSlots(Map.of(family.codecFamily(), 3));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(3840)
            .height(2160)
            .bitrate(40_000_000L)
            .build());

    var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(family.codecFamily());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::videoBitrate)
        .containsExactlyInAnyOrder(
            tuple("2160p", family.bitrate2160p()),
            tuple("1440p", family.bitrate1440p()),
            tuple("1080p", 5_000_000L),
            tuple("720p", 3_000_000L),
            tuple("480p", 1_500_000L),
            tuple("360p", 800_000L));
  }

  // The AV1 rates follow the HEVC ladder of Apple's HLS Authoring Specification, and H.264 needs
  // more for the same picture (ADR 0050). Smaller tiers keep one rate for both families.
  static Stream<FamilyBitrates> codecFamiliesAndTheirLargestTiersBitrates() {
    return Stream.of(
        FamilyBitrates.builder()
            .codecFamily("av1")
            .bitrate2160p(11_600_000L)
            .bitrate1440p(8_100_000L)
            .build(),
        FamilyBitrates.builder()
            .codecFamily("h264")
            .bitrate2160p(20_000_000L)
            .bitrate1440p(12_000_000L)
            .build());
  }

  @Builder
  record FamilyBitrates(String codecFamily, long bitrate2160p, long bitrate1440p) {}

  @Test
  @DisplayName(
      "Should start only the 480p variant when an Auto stream session uses the default ladder")
  void shouldStartOnlyThe480pVariantWhenAnAutoStreamSessionUsesTheDefaultLadder() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.variantLabel()).isEqualTo("480p");
          assertThat(request.startSequenceNumber()).isZero();
        });
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
  }

  @Test
  @DisplayName(
      "Should list the variant nearest 2000 kb/s first and the others from highest to lowest when"
          + " an Auto stream session encodes")
  void
      shouldListTheVariantNearest2000KbpsFirstAndTheOthersFromHighestToLowestWhenAnAutoStreamSessionEncodes() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .width(1280)
            .height(720)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(playlist.lines().filter(line -> line.contains("/stream.m3u8?")))
        .containsExactly(
            "480p/stream.m3u8?" + streamUrlQuery(session, "t"),
            "720p/stream.m3u8?" + streamUrlQuery(session, "t"),
            "360p/stream.m3u8?" + streamUrlQuery(session, "t"));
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

  @Test
  @DisplayName("Should offer only the copy when Original copies the video")
  void shouldOfferOnlyTheCopyWhenOriginalCopiesTheVideo() {
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
    assertThat(session.getHandle()).isPresent();
  }

  @Test
  @DisplayName("Should list the encoded variants below the copy when Auto copies the video")
  void shouldListTheEncodedVariantsBelowTheCopyWhenAutoCopiesTheVideo() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactly(
            tuple("720p", 1280, 720), tuple("480p", 854, 480), tuple("360p", 640, 360));
  }

  @Test
  @DisplayName("Should start only the copy when an Auto stream session lists lower variants")
  void shouldStartOnlyTheCopyWhenAnAutoStreamSessionListsLowerVariants() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(copy -> {
          assertThat(copy.variantLabel()).isEqualTo(StreamSession.defaultVariant());
          assertThat(copy.transcodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
        });
  }

  @Test
  @DisplayName("Should leave out a lower variant when the copy's bitrate does not exceed it")
  void shouldLeaveOutALowerVariantWhenTheCopysBitrateDoesNotExceedIt() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(2_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "360p");
  }

  @Test
  @DisplayName("Should list every lower variant when the probe does not know the copy's bitrate")
  void shouldListEveryLowerVariantWhenTheProbeDoesNotKnowTheCopysBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // The 2.95 Mb/s copy fits a maximum of 3.72 Mb/s beside its 768 kb/s E-AC-3. The variants share
  // that audio (ADR 0043), so 3 Mb/s 720p costs too much. It would fit beside the 640 kb/s step.
  @Test
  @DisplayName(
      "Should leave out a lower variant when it fits the maximum bitrate only beside a lower audio"
          + " step than the copy's")
  void shouldLeaveOutALowerVariantWhenItFitsTheMaximumBitrateOnlyBesideALowerAudioStep() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(3_720_000).build())
                .videoBitrate(OptionalLong.of(2_950_000L))
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "360p");
  }

  // The 1080p tier's bitrate is far below this copy's, but a second 1080p picture gives the player
  // nothing smaller to switch to (ADR 0050).
  @Test
  @DisplayName(
      "Should leave out an encoded variant of the copy's own picture size when the copy's bitrate"
          + " exceeds that variant's")
  void shouldLeaveOutAVariantOfTheCopysOwnPictureSizeWhenTheCopysBitrateExceedsIt() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(20_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // The stream URLs sign the decision, so it names no encode that the stream session never runs.
  @Test
  @DisplayName(
      "Should plan no lower variant encode beside a copy when no quality tier is smaller than the"
          + " source")
  void shouldPlanNoLowerVariantEncodeBesideACopyWhenNoQualityTierIsSmallerThanTheSource() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(640).height(360).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
    assertThat(session.getTranscodeDecision().lowerVariantEncode()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list the copy first and each lower variant below it when Auto copies the video")
  void shouldListTheCopyFirstAndEachLowerVariantBelowItWhenAutoCopiesTheVideo() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(listedVariants(session))
        .containsExactly("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF")))
        .extracting(StreamSessionServiceTest::codecsAttribute)
        .containsExactly(
            "avc1.640028,mp4a.40.2",
            "avc1.64001F,mp4a.40.2",
            "avc1.64001E,mp4a.40.2",
            "avc1.64001E,mp4a.40.2");
  }

  @Test
  @DisplayName(
      "Should start the lower variant's encode when the player first requests one of its"
          + " segments")
  void shouldStartTheLowerVariantsEncodeWhenThePlayerFirstRequestsOneOfItsSegments() {
    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.variantLabel()).isEqualTo("480p");
    assertThat(lower.transcodeDecision().transcodeMode()).isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(lower.transcodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.H264_HIGH);
    assertThat(lower.width()).isEqualTo(854);
    assertThat(lower.startSequenceNumber()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should run a lower variant on the copy's segments when it starts after segment zero")
  void shouldRunALowerVariantOnTheCopysSegmentsWhenItStartsAfterSegmentZero() {
    // A keyframe every 2 s up to 118 s leaves the last 6 s slot, 120 s to 121 s, without one, so
    // the copy lists 20 segments where the grid has 21.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(121))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), Duration.ofSeconds(119)))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.mediaSegmentCount()).isEqualTo(20);
    // The encode reads from the last keyframe at least half a second before 12 s, not from the
    // copy's keyframe at 12 s.
    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofSeconds(10));
  }

  @Test
  @DisplayName("Should read a lower variant from the source's start when it starts at segment zero")
  void shouldReadALowerVariantFromTheSourcesStartWhenItStartsAtSegmentZero() {
    var lower = firstLowerVariantJobFor("480p", "480p/segment0.m4s");

    assertThat(lower.keyframeSeekPosition()).isEmpty();
    assertThat(lower.readFromLastKeyframePresentingAtOrBefore()).isEmpty();
  }

  // At the 6 s period, keyframes 10 s apart open the copy's segments at 0, 10, 20, 30 and 40 s, so
  // segment 3 starts at 30 s, in slot 5. The encode reads from the last keyframe at least half a
  // second before that start, at 20 s, not from one before slot 3's grid start at 18 s.
  @Test
  @DisplayName(
      "Should seek a lower variant's encode from the last keyframe at least half a second before"
          + " the copy's start of its first segment when the copy merges slots")
  void shouldSeekALowerVariantsEncodeFromTheKeyframeBeforeTheCopysStartWhenTheCopyMergesSlots() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(50))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(40)))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment3.m4s");

    assertThat(lower.startSequenceNumber()).isEqualTo(3);
    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofSeconds(20));
  }

  // The keyframes at 5.8 s and 7 s lie on both sides of slot 1's start at 6 s. The copy's segment 1
  // opens at 7 s, so the encode reads from 5.8 s, half a second or more before it.
  @Test
  @DisplayName(
      "Should seek a lower variant from the keyframe before the copy's start when that start lies"
          + " inside its slot")
  void shouldSeekALowerVariantFromTheKeyframeBeforeTheCopysStartWhenThatStartLiesInsideItsSlot() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(keyframesAtMillis(0, 5_800, 7_000, 13_000, 19_000))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment1.m4s");

    assertThat(lower.keyframeSeekPosition()).contains(Duration.ofMillis(5_800));
    assertThat(lower.readFromLastKeyframePresentingAtOrBefore()).contains(Duration.ofMillis(6_500));
  }

  // The copy's segments open at its keyframes, and the lower variant forces its keyframes at the
  // same exact starts, so a player that switches between them at a segment boundary repeats or
  // skips less than one output frame (ADR 0050).
  @Test
  @DisplayName(
      "Should carry the copy's exact segment starts when the player requests a lower variant")
  void shouldCarryTheCopysExactSegmentStartsWhenThePlayerRequestsALowerVariant() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(50))
            .keyframes(keyframesAtMillis(0, 6_500, 12_500, 23_000, 31_000, 40_000))
            .build());

    var lower = firstLowerVariantJobFor("480p", "480p/segment2.m4s");

    assertThat(lower.exactSegmentStarts())
        .hasValue(
            new ExactSegmentStarts(
                List.of(0L, 6_500L, 12_500L, 23_000L, 31_000L, 40_000L), new Fraction(1, 1_000)))
        .isEqualTo(transcodeExecutor.getStartedRequests().getFirst().exactSegmentStarts());
  }

  // RFC 8216 §6.2.4: a player can switch between variants whose content has matching timestamps and
  // one target duration. The copy merges the slots [12 s, 18 s) and [24 s, 30 s), so each lower
  // variant lists its four segments, not the plain grid's six.
  @Test
  @DisplayName(
      "Should list the copy's merged segments in each lower variant's media playlist when the"
          + " copy merges slots without a keyframe")
  void shouldListTheCopysMergedSegmentsInEachLowerVariantsPlaylistWhenTheCopyMergesSlots() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(36)))
            .build());
    var playlists = new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p")
        .allSatisfy(label -> {
          var playlist = playlists.generateMediaPlaylist(session, label, "token");
          assertThat(extinfDurations(playlist))
              .containsExactly("10.000000", "10.000000", "10.000000", "6.000000");
          assertThat(playlist).contains("#EXT-X-TARGETDURATION:10\n");
        });
  }

  // Creates an Auto copy session, then requests a lower variant's segment as its player would, and
  // answers the job that the request started.
  private TranscodeRequest firstLowerVariantJobFor(String variantLabel, String segmentName) {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    var delivery =
        CompletableFuture.supplyAsync(
            () -> coordinator.deliver(registration, variantLabel, segmentName));
    transcodeExecutor.awaitStartedRequestCount(2);
    upload(session, variantLabel, segmentName);

    assertThat(delivery.join()).isInstanceOf(SegmentDelivery.Ready.class);
    return transcodeExecutor.getStartedRequests().getLast();
  }

  @Test
  @DisplayName("Should list every variant when the upload budget is off")
  void shouldListEveryVariantWhenTheUploadBudgetIsOff() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list only the variants below the first-listed variant that fit when the first-listed"
          + " variant would take the active streams over the upload budget")
  void shouldListOnlyTheVariantsThatFitWhenTheFirstListedVariantWouldTakeStreamsOverTheBudget() {
    // Streams get 80% of 8 Mb/s, 6.4 Mb/s. The active copy's 5 Mb/s average leaves 1.4 Mb/s, room
    // for 360p (0.925 Mb/s) and not for the encode's first-listed 480p (1.625 Mb/s).
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should leave out every variant that does not fit the upload budget when another stream is"
          + " active")
  void shouldLeaveOutEveryVariantThatDoesNotFitTheUploadBudgetWhenAnotherStreamIsActive() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy's 5 Mb/s average: 480p (1.625 Mb/s
    // average) fits, and 720p (3.125 Mb/s) and 1080p (5.125 Mb/s) do not.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(10);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName("Should keep the lowest variant when no variant fits the upload budget")
  void shouldKeepTheLowestVariantWhenNoVariantFitsTheUploadBudget() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list the copy, Original's only variant, when the copy does not fit the upload budget")
  void shouldListTheCopyOriginalsOnlyVariantWhenTheCopyDoesNotFitTheUploadBudget() {
    // 80% of 1 Mb/s leaves nothing beside the active copy's 5 Mb/s average, but Original lists no
    // other variant beside its copy, so the copy is the lowest variant and stays.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build());

    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list only the copy's lower variants that fit when the copy would take the active"
          + " streams over the upload budget")
  void shouldListOnlyTheCopysLowerVariantsThatFitWhenTheCopyWouldTakeActiveStreamsOverTheBudget() {
    // Streams get 80% of 11 Mb/s, 8.8 Mb/s. The active copy counts at its 5 Mb/s average, which
    // leaves 3.8 Mb/s: the next copy (5 Mb/s) does not fit, and its 720p variant (3.125 Mb/s
    // average) does.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(listedVariants(session))
        .containsExactly("720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
  }

  // A stream URL keeps the lower variants that the server chose before it measured the copy. The
  // other copy leaves 0.6 of 5.6 Mb/s, room for this copy's 0.5 and not for the 0.8 of 360p.
  @Test
  @DisplayName(
      "Should list only the copy when it fits the upload budget and none of its lower variants do")
  void shouldListOnlyTheCopyWhenItFitsTheUploadBudgetAndNoneOfItsLowerVariantsDo() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(7);
    var session =
        copyLadderSessionBuilder()
            .mediaProbe(defaultProbeBuilder().bitrate(500_000).build())
            .build();

    assertThat(service.startAgain(session)).isTrue();

    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
  }

  // The other copy leaves 1.4 of 6.4 Mb/s, room for 360p. At the lower speed it leaves 0.6 of 5.6,
  // less than the 0.8 of 360p. This copy counts at its audio alone, so it seems to fit.
  @Test
  @DisplayName(
      "Should list every variant when none of the lower variants of a copy with an unknown bitrate"
          + " fits the upload budget")
  void shouldListEveryVariantWhenNoLowerVariantOfACopyWithAnUnknownBitrateFitsTheUploadBudget() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createACopyWithAnUnknownBitrate();
    assertThat(listedVariants(session)).containsExactly("stream.m3u8", "360p/stream.m3u8");

    setInternetUploadMegabitsPerSecond(7);

    assertThat(listedVariants(session)).containsExactlyElementsOf(THE_COPY_AND_ITS_LOWER_VARIANTS);
  }

  // The other copy leaves room for 360p, but every job slot is taken.
  @Test
  @DisplayName(
      "Should list every variant when no lower variant of a copy with an unknown bitrate that fits"
          + " the upload budget can start")
  void shouldListEveryVariantWhenNoLowerVariantOfACopyWithAnUnknownBitrateCanStart() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createACopyWithAnUnknownBitrate();
    assertThat(listedVariants(session)).containsExactly("stream.m3u8", "360p/stream.m3u8");

    transcodeExecutor.limitJobSlots(0);

    assertThat(listedVariants(session)).containsExactlyElementsOf(THE_COPY_AND_ITS_LOWER_VARIANTS);
  }

  private StreamSession createACopyWithAnUnknownBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0).build());
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  // The player plays the variant that the stream session started for its playlist until it
  // receives a segment, so a failure that it reports before then is that variant's.
  @Test
  @DisplayName(
      "Should answer the variant started for the playlist as the played one when the upload budget"
          + " leaves out the copy and the player has received no segment")
  void shouldAnswerTheVariantStartedForThePlaylistAsPlayedWhenTheBudgetLeavesOutTheCopy() {
    var session = createCopyThatTheUploadBudgetLeavesOut();

    assertThat(service.playedVariantOf(session.getRegistration())).contains("720p");
  }

  // The player's first media request arrives before its segment does, and a failure that it reports
  // in between is that variant's.
  @Test
  @DisplayName(
      "Should answer the requested variant as the played one when the player has requested a media"
          + " segment and received none")
  void shouldAnswerTheRequestedVariantAsPlayedWhenThePlayerHasRequestedASegmentAndReceivedNone() {
    var session = createCopyThatTheUploadBudgetLeavesOut();

    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "480p", "480p/segment0.m4s");

    assertThat(service.playedVariantOf(session.getRegistration())).contains("480p");
  }

  // The player shows what it buffered while it waits for the variant that it switches to.
  @Test
  @DisplayName(
      "Should answer the last delivered variant as the played one when the player requests another"
          + " variant and has received no segment of it")
  void shouldAnswerTheLastDeliveredVariantAsPlayedWhenThePlayerRequestsAnother() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = createCopyThatTheUploadBudgetLeavesOut();
    assertThat(coordinator.deliver(session.getRegistration(), "720p", "720p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "480p", "480p/segment1.m4s");

    assertThat(service.playedVariantOf(session.getRegistration())).contains("720p");
  }

  @Test
  @DisplayName(
      "Should answer no played variant when the copy started and the player has requested no media"
          + " segment, or when the stream session ended")
  void shouldAnswerNoPlayedVariantWhenThePlayerRequestedNoneOrTheStreamSessionEnded() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var beforeAnyRequest = service.playedVariantOf(session.getRegistration());
    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "720p", "720p/segment0.m4s");

    service.endStreamSession(session.getRegistration());

    assertThat(beforeAnyRequest).isEmpty();
    assertThat(service.playedVariantOf(session.getRegistration())).isEmpty();
  }

  // Streams get 80% of 11 Mb/s. Another copy counts at its 5 Mb/s average, so this one does not
  // fit, and its 720p variant does.
  private StreamSession createCopyThatTheUploadBudgetLeavesOut() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  @Test
  @DisplayName(
      "Should count another stream session at the variant that its player requests when that is not"
          + " its first-listed variant")
  void shouldCountAnotherStreamAtItsRequestedVariantWhenThatIsNotItsFirstListedVariant() {
    // The other player downloads 360p (0.925 Mb/s), so 80% of 4 Mb/s leaves 2.275 Mb/s, room for
    // 480p (1.625 Mb/s). Counted at its first-listed 480p, the other stream session would leave
    // 1.575 Mb/s, and only 360p would stay.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var other = createEncodeSession();
    assertThat(coordinator.deliver(other.getRegistration(), "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    setInternetUploadMegabitsPerSecond(4);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its probed average bitrate when the bitrate"
          + " scan has not run")
  void shouldCountADirectPlayAtItsProbedAverageBitrateWhenTheBitrateScanHasNotRun() {
    // Direct play sends the source file at its probed 5 Mb/s average, so 80% of 9 Mb/s leaves
    // 2.2 Mb/s, room for 480p (1.625 Mb/s) and not for 720p (3.125 Mb/s). Headroom would make the
    // direct play count at 6 Mb/s and leave no room for 480p.
    probeResults.setDefaultProbe(directPlayableProbe());
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the only other stream session is"
          + " suspended")
  void shouldCountNoOtherStreamAgainstTheUploadBudgetWhenTheOnlyOtherOneIsSuspended() {
    var suspended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the suspended
    // copy's 5 Mb/s counts nothing.
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list every variant for a stream session that its client reached over the local"
          + " network when the upload budget leaves less than its lowest variant")
  void shouldListEveryVariantForALocalNetworkStreamSessionWhenTheBudgetLeavesLessThanItsLowest() {
    // 80% of 1 Mb/s leaves nothing beside the active copy's 5 Mb/s average, which would leave only
    // 360p for a stream session counted against the budget.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);
    probeResults.setDefaultProbe(encodedSourceProbe());

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .networkRoute(NetworkRoute.LOCAL_NETWORK)
                    .build()));

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the client of the only other"
          + " stream session reached the server over the local network")
  void shouldCountNoOtherStreamAgainstTheBudgetWhenTheOnlyOtherClientUsesTheLocalNetwork() {
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the other copy's
    // 5 Mb/s counts nothing.
    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the only other stream session is"
          + " a direct play over the local network")
  void shouldCountNoOtherStreamAgainstTheBudgetWhenTheOnlyOtherOneIsALocalNetworkDirectPlay() {
    // The direct play's 5 Mb/s source would leave 0.6 Mb/s of the 5.6 Mb/s share if it counted,
    // less than 480p's 1.625 Mb/s average.
    probeResults.setDefaultProbe(directPlayableProbe());
    accepted(
        service.createSession(
            directPlayCommand(seedMediaFile().getId())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @ParameterizedTest
  @CsvSource({"LOCAL_NETWORK, 480p/stream.m3u8", "INTERNET, 360p/stream.m3u8"})
  @DisplayName(
      "Should count a stream session by the network route that its client attested when it starts"
          + " again")
  void shouldCountAStreamSessionByItsAttestedNetworkRouteWhenItStartsAgain(
      NetworkRoute route, String firstListed) {
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the other copy's
    // 5 Mb/s counts nothing.
    setInternetUploadMegabitsPerSecond(7);
    assertThat(service.startAgain(defaultSessionBuilder().networkRoute(route).build())).isTrue();

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo(firstListed);
  }

  // ADR 0104: the stream sessions of one playback session do not compete for the upload budget.
  @Test
  @DisplayName(
      "Should start and list the variants that fit beside no other stream when an audio track switch"
          + " replaces a direct play that would leave room for the lowest variant alone")
  void shouldStartAndListTheVariantsThatFitAloneWhenATrackSwitchReplacesADirectPlay() {
    // 80% of 8 Mb/s holds every variant, but only 360p fits beside the direct play's 5 Mb/s. The
    // second audio track runs past the video, so HLS encodes the video up to that track's end.
    probeResults.setDefaultProbe(directPlayableProbeWhoseSecondAudioTrackRunsPastTheVideo());
    setInternetUploadMegabitsPerSecond(8);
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

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p");
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(listedVariants(ready.session()))
                    .containsExactly(
                        "480p/stream.m3u8",
                        "1080p/stream.m3u8",
                        "720p/stream.m3u8",
                        "360p/stream.m3u8"));
  }

  private static MediaProbe directPlayableProbeWhoseSecondAudioTrackRunsPastTheVideo() {
    var videoEnd = Duration.ofMinutes(120);
    var lastEnd = videoEnd.plusSeconds(20);
    var ends = List.of(videoEnd, videoEnd, lastEnd);
    var streams =
        directPlayableProbeWithAudioIn("eng", "fra").streams().stream()
            .map(
                stream -> stream.toBuilder().endTime(Optional.of(ends.get(stream.index()))).build())
            .toList();
    return directPlayableProbeBuilder().duration(lastEnd).streams(streams).build();
  }

  @Test
  @DisplayName(
      "Should list every variant when only another stream session of the same playback session would"
          + " take the streams over the upload budget")
  void shouldListEveryVariantWhenOnlyTheSamePlaybackSessionsOtherStreamWouldExceedTheBudget() {
    // A track switch keeps the replaced stream session until the new one started. The player can
    // read the old one's playlist again meanwhile. 80% of 8 Mb/s holds each of the two alone.
    var playbackSessionId = UUID.randomUUID();
    probeResults.setDefaultProbe(encodedSourceProbe());
    var replaced = createSessionOf(playbackSessionId);
    probeResults.setDefaultProbe(defaultProbeBuilder().build());
    createSessionOf(playbackSessionId);

    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(replaced))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  // ADR 0104: the server counts only the stream session with the highest average of each playback
  // session.
  @Test
  @DisplayName(
      "Should keep a variant that fits beside the higher average of another playback session's two"
          + " stream sessions when it does not fit beside both")
  void shouldKeepAVariantThatFitsBesideTheHigherOfTwoAveragesWhenItDoesNotFitBesideBoth() {
    // The copy's 5 Mb/s leaves 2.2 Mb/s of the 7.2 Mb/s share, room for 480p (1.625 Mb/s) and not
    // for 720p (3.125 Mb/s). The encode's 1.625 Mb/s would leave room for 720p, and both together
    // for 360p alone.
    var playbackSessionId = UUID.randomUUID();
    createSessionOf(playbackSessionId);
    probeResults.setDefaultProbe(encodedSourceProbe());
    createSessionOf(playbackSessionId);
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count the running stream session of another playback session when its suspended one"
          + " has the higher average")
  void shouldCountTheRunningStreamOfAnotherPlaybackSessionWhenItsSuspendedOneHasTheHigherAverage() {
    // The running encode's 1.625 Mb/s leaves 4.775 Mb/s of the 6.4 Mb/s share, room for 720p
    // (3.125 Mb/s) and not for 1080p (5.125 Mb/s). The suspended copy's 5 Mb/s would leave room for
    // 360p alone, and a playback session that counts nothing would leave room for 1080p.
    var playbackSessionId = UUID.randomUUID();
    var suspended = createSessionOf(playbackSessionId);
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);
    probeResults.setDefaultProbe(encodedSourceProbe());
    createSessionOf(playbackSessionId);
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly("480p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count the streams of the other playback sessions together against the upload budget"
          + " when more than one plays")
  void shouldCountTheOtherPlaybackSessionsStreamsTogetherWhenMoreThanOnePlays() {
    // The copy's 5 Mb/s and the other encode's 1.625 Mb/s leave 2.175 Mb/s of the 8.8 Mb/s share,
    // room for 480p (1.625 Mb/s) and not for 720p (3.125 Mb/s), which would fit beside either one.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    createEncodeSession();
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  private StreamSession createSessionOf(UUID playbackSessionId) {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .playbackSessionId(playbackSessionId)
                .build()));
  }

  @Test
  @DisplayName(
      "Should start the top variant that the upload budget keeps when it creates a stream session"
          + " whose first-listed variant the budget leaves out")
  void shouldStartTheTopKeptVariantWhenItCreatesAStreamSessionWhoseFirstListedVariantIsLeftOut() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy's 5 Mb/s average, so the encode's
    // playlist leaves out its first-listed 480p and keeps only 360p.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("360p");
  }

  @Test
  @DisplayName("Should start the first-listed variant up front when it fits the upload budget")
  void shouldStartTheFirstListedVariantUpFrontWhenItFitsTheUploadBudget() {
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(started -> {
          assertThat(started.registration()).isEqualTo(session.getRegistration());
          assertThat(started.variantLabel()).isEqualTo("480p");
        });
  }

  @Test
  @DisplayName("Should direct-play when the upload budget leaves no room for the source")
  void shouldDirectPlayWhenTheUploadBudgetLeavesNoRoomForTheSource() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);
    probeResults.setDefaultProbe(directPlayableProbe());

    var session =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should still copy the video when the upload budget leaves no room for the copy")
  void shouldStillCopyTheVideoWhenTheUploadBudgetLeavesNoRoomForTheCopy(VideoQuality quality) {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(quality).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName("Should report that no stream session counts when the upload budget is off")
  void shouldReportThatNoStreamSessionCountsWhenTheUploadBudgetIsOff() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.BUDGET_OFF);
  }

  @Test
  @DisplayName(
      "Should report that an active stream session over the internet counts when the upload budget"
          + " is on")
  void shouldReportThatAnActiveInternetStreamSessionCountsWhenTheUploadBudgetIsOn() {
    setInternetUploadMegabitsPerSecond(20);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
  }

  @Test
  @DisplayName(
      "Should report that a stream session reached over the local network does not count, even when"
          + " the upload budget is off")
  void shouldReportThatALocalNetworkStreamSessionDoesNotCountEvenWhenTheBudgetIsOff() {
    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .networkRoute(NetworkRoute.LOCAL_NETWORK)
                    .build()));

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.LOCAL_NETWORK_ATTESTED);
  }

  @Test
  @DisplayName("Should report that a stream session does not count when it is suspended")
  void shouldReportThatAStreamSessionDoesNotCountWhenItIsSuspended() {
    setInternetUploadMegabitsPerSecond(20);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
  }

  @Test
  @DisplayName(
      "Should report the same active stream sessions by network route and the same total average"
          + " bitrate of the internet streams when the upload budget turns on")
  void shouldReportTheSameActiveStreamsAndInternetBitrateWhenTheUploadBudgetTurnsOn() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    var suspended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);

    // Only the active copy over the internet sends over the internet upload, at its 5 Mb/s
    // average. The suspended stream session is not active, so no gauge counts it.
    assertThat(internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(activeStreams("internet")).isOne();
    assertThat(activeStreams("local_network")).isOne();

    setInternetUploadMegabitsPerSecond(20);

    assertThat(internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(activeStreams("internet")).isOne();
    assertThat(activeStreams("local_network")).isOne();
  }

  @Test
  @DisplayName("Should report every upload budget gauge when the server settings cannot be read")
  void shouldReportEveryUploadBudgetGaugeWhenTheServerSettingsCannotBeRead() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var withoutStoredSettings = new FakeServerSettingsRepository();
    withoutStoredSettings.deleteAll();
    var isolatedMeters = new SimpleMeterRegistry();
    // The gauges refer to the budget weakly, so the field keeps it until the test ends.
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(
                new ServerSettingsService(
                    new FakeAuthorizationService(
                        AuthenticatedIdentityFixture.accountScopedBuilder().build()),
                    withoutStoredSettings,
                    _ -> {}))
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .otherInstances(Map::of)
            .properties(streamingProperties())
            .meterRegistry(isolatedMeters)
            .build();

    // A gauge whose read fails reports NaN, as one that read the missing settings row would. The
    // three gauges are the active streams over the internet and over the local network, and the
    // internet streams' total average bitrate; no gauge repeats the setting.
    assertThat(isolatedMeters.getMeters())
        .filteredOn(Gauge.class::isInstance)
        .extracting(meter -> ((Gauge) meter).value())
        .containsExactlyInAnyOrder(1.0, 0.0, 5_000_000.0);
  }

  @Test
  @DisplayName(
      "Should leave out variants by the upload budget that it read when a ServerAdmin turns the"
          + " budget off while the server builds the playlist")
  void shouldLeaveOutVariantsByTheBudgetThatItReadWhenAServerAdminTurnsItOffDuringThePlaylist() {
    // 8 Mb/s leaves room for 360p alone beside the active copy. Without the copy's 5 Mb/s, the same
    // 6.4 Mb/s share would hold every variant.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(
                new ServerSettingsService(
                    new FakeAuthorizationService(
                        AuthenticatedIdentityFixture.accountScopedBuilder().build()),
                    new UploadBudgetTurnedOffAfterOneRead(8),
                    _ -> {}))
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .otherInstances(Map::of)
            .properties(streamingProperties())
            .meterRegistry(new SimpleMeterRegistry())
            .build();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static final class UploadBudgetTurnedOffAfterOneRead
      extends FakeServerSettingsRepository {

    private boolean read;

    private UploadBudgetTurnedOffAfterOneRead(int megabitsPerSecond) {
      super.findAll().getFirst().setInternetUploadMegabitsPerSecond(megabitsPerSecond);
    }

    @Override
    public List<ServerSettings> findAll() {
      if (read) {
        super.findAll().getFirst().setInternetUploadMegabitsPerSecond(null);
      }

      read = true;
      return super.findAll();
    }
  }

  @Test
  @DisplayName(
      "Should count each variant that the upload budget leaves out when the server serves a"
          + " playlist")
  void shouldCountEachVariantThatTheUploadBudgetLeavesOutWhenTheServerServesAPlaylist() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy, which leaves out 1080p and 720p.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(10);
    var session = createEncodeSession();
    assertThat(withheldVariants()).isZero();

    listedVariants(session);

    assertThat(withheldVariants()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should deliver the first variant of the playlist when the worker job slots fill between"
          + " creating the stream session and serving its first playlist")
  void shouldDeliverThePlaylistsFirstVariantWhenTheJobSlotsFillBeforeTheFirstPlaylist() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The budget leaves out the encode's first-listed 480p. Encodes over the local network then ask
    // for each of the workers' 3 job slots before the player reads its playlist.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    for (var encode = 0; encode < 3; encode++) {
      service.createSession(localNetworkEncode());
    }

    assertThat(transcodeExecutor.availableSlots()).isZero();

    var firstVariant = listedVariants(session).getFirst().split("/")[0];
    assertThat(
            coordinator.deliver(
                session.getRegistration(), firstVariant, firstVariant + "/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should start the first-listed variant in the place of the variant that creation started"
          + " when the first playlist no longer leaves the first-listed variant out")
  void shouldStartTheFirstListedVariantInThePlaceOfTheCreationStartedVariantWhenTheBudgetFrees() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // Creation starts 360p instead of 480p, and two other encodes take the rest of the workers' 3
    // job slots. The copy ends before the player reads its playlist, so 480p fits again.
    transcodeExecutor.limitJobSlots(3);
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    for (var encode = 0; encode < 2; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    service.endStreamSession(copy.getRegistration());

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the playlist whole when the job attempt of a variant that the budget keeps ended"
          + " and no worker has a free job slot for one")
  void shouldKeepThePlaylistWholeWhenNoWorkerHasAFreeJobSlotForTheKeptVariants() {
    // The budget would keep 480p, which the playlist lists first, and 360p. The job attempt for
    // 480p ended, and three other encodes took the workers' 3 job slots.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    transcodeExecutor.markDead(session.getStreamSessionId(), "480p");
    for (var encode = 0; encode < 3; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    setInternetUploadMegabitsPerSecond(10);

    assertThat(transcodeExecutor.availableSlots()).isZero();
    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should deliver the top kept variant's first segment when another stream session asks for the"
          + " last job slot after the playlist that leaves the first-listed variant out")
  void shouldDeliverTheTopKeptVariantWhenAnotherSessionAsksForTheLastSlotAfterThePlaylist() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The playlist starts at 360p. Two encodes leave one of the workers' 3 job slots free, and a
    // third encode asks for it after the playlist is served.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    for (var encode = 0; encode < 2; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    service.createSession(localNetworkEncode());

    assertThat(coordinator.deliver(registration, "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver the top kept variant when another stream session asks for the last job slot"
          + " after a playlist served again leaves out the variant that the player plays")
  void shouldDeliverTheTopKeptVariantWhenAPlaylistServedAgainLeavesOutThePlayedVariant() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // The player plays 480p before the budget is on. The playlist served again starts 360p in the
    // last of the workers' 3 job slots, before another encode asks for it.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    service.createSession(localNetworkEncode());

    assertThat(coordinator.deliver(registration, "360p", "360p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist served again started when a request for the played"
          + " variant arrives after it")
  void shouldKeepThePlaylistsStartedVariantWhenARequestForThePlayedVariantArrivesAfterIt() {
    // 360p takes the last of the workers' 3 job slots while the player plays 480p. A request for
    // 480p's next segment, sent before the player read the new playlist, must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should free the job slot of the variant that a playlist started when a later playlist lists"
          + " the played variant again and the player goes on with it")
  void shouldFreeThePlaylistsVariantsSlotWhenALaterPlaylistListsThePlayedVariantAgain() {
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    deliverTheNext480pSegment(session);

    accepted(service.createSession(localNetworkEncode()));
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist started when the playlists after it list the played"
          + " variant again and then leave it out again")
  void shouldKeepThePlaylistsVariantWhenTheLastPlaylistLeavesThePlayedVariantOutAgain() {
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    deliverTheNext480pSegment(session);

    assertThat(service.createSession(localNetworkEncode()))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start the variant whose initialization segment the player requests in the place of"
          + " the variant that an earlier playlist started when no job slot is free")
  void shouldStartTheRequestedInitVariantInTheEarlierPlaylistsVariantsPlaceWhenNoSlotIsFree() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    turnTheUploadBudgetOff();
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(coordinator.deliver(session.getRegistration(), "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver the playlist's variant when another encode takes the job slot that it gave up"
          + " for a requested initialization segment")
  void shouldDeliverThePlaylistsVariantWhenAnotherEncodeTakesTheJobSlotThatItGaveUp() {
    // Another server instance's encode takes 360p's slot before 720p starts, so the workers have 2
    // slots left for this instance's encodes. 720p does not start.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.afterNextVariantStop(() -> transcodeExecutor.limitJobSlots(2));
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);

    var delivery = coordinator.deliver(registration, "360p", "360p/segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the playlist's variant when the player requests another variant's initialization"
          + " segment and the playlist's variant runs on a worker that takes no more job attempts")
  void shouldKeepThePlaylistsVariantWhenAnInitRequestCouldNotUseItsWorkersJobSlot() {
    // 360p's worker ends its job attempts without taking more, and a full one joins. The slot that
    // 360p would give up starts no 720p.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.setExecutionTargets(List.of(H264_WORKER));

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the playlist's variant when the player requests an audio rendition's"
          + " initialization segment after the played variant ended and no job slot is free")
  void shouldKeepThePlaylistsVariantWhenAnAudioInitRequestComesAfterThePlayedVariantEnded() {
    // The played 480p would write the audio. Its job attempt ended, and another encode took its job
    // slot. Any job attempt that starts now stores the initialization segment.
    transcodeExecutor.setDeliversAudioRenditions(true);
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).contains(1);
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    accepted(service.createSession(localNetworkEncode()));
    storeAsEachVariantStarts(registration, "audio/1/init.mp4");

    var delivery = coordinator.deliverAudioRendition(registration, 1, "init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should replace the playlist's variant at the requested segment when an earlier request had"
          + " started that variant at another segment before the playlist started it again")
  void shouldReplaceThePlaylistsVariantAtTheRequestedSegmentWhenAnEarlierRequestHadStartedIt() {
    // The player asked for 360p's segment 1 and went back to 480p, which stopped 360p. The playlist
    // starts 360p again after segment 10, where the player is, and that job attempt ends.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    segmentStore.addSegment(registration, "480p/segment10.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment10.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    storeAsEachVariantStarts(registration, "360p/segment11.m4s");

    assertThat(coordinator.deliver(registration, "360p", "360p/segment11.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(request -> request.variantLabel().equals("360p"))
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(1, 11, 11);
  }

  @Test
  @DisplayName(
      "Should keep the played variant when the player requests another variant's initialization"
          + " segment after the playlist's variant ended and no job slot is free")
  void shouldKeepThePlayedVariantWhenAnInitRequestComesAfterThePlaylistsVariantEnded() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playWhileAPlaylistStarts360pInTheLastJobSlot();
    var registration = session.getRegistration();
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    accepted(service.createSession(localNetworkEncode()));

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the played variant when the player asks again for the initialization segment of"
          + " a variant whose job attempt ended, as the playlist's variant did, and no job slot is"
          + " free")
  void shouldKeepThePlayedVariantWhenAnInitIsRetriedAfterThePlaylistsVariantEnded() {
    // 480p plays in one of the workers' 2 job slots. 720p ends without its initialization segment,
    // then 360p, which the playlist started. Another encode takes the free slot.
    transcodeExecutor.limitJobSlots(2);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    accepted(service.createSession(localNetworkEncode()));
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player plays when a playlist lists it during a switch and"
          + " the player requests a third variant's initialization segment")
  void shouldKeepThePlayedVariantWhenAPlaylistListsItDuringASwitchAndAThirdInitIsRequested() {
    // The player plays 360p, which creation started, and switches to 480p from a playlist that it
    // read before the budget was on. Another encode takes the last of the workers' 3 job slots.
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    assertThat(coordinator.deliver(registration, "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/segment1.m4s");
    accepted(service.createSession(localNetworkEncode()));
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session starts past the media end"
          + " and the budget would leave the first-listed variant out")
  void shouldListEveryVariantAndStartNoneWhenTheStreamSessionStartsPastTheMediaEnd() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    probeResults.setDefaultProbe(encodedSourceProbe());
    var pastTheEnd =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .startPosition(Optional.of(Duration.ofDays(1)))
            .build();
    var session = accepted(service.createSession(pastTheEnd));

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session ends while the server"
          + " builds a playlist that would leave the first-listed variant out")
  void shouldListEveryVariantAndStartNoneWhenTheStreamSessionEndsDuringItsPlaylist() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    service.endStreamSession(session.getRegistration());

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  // The player plays 480p, and other encodes take the rest of the workers' 3 job slots.
  private StreamSession playWhileAPlaylistStarts360pInTheLastJobSlot() {
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    accepted(service.createSession(localNetworkEncode()));
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(transcodeExecutor.availableSlots()).isZero();
    return session;
  }

  private void deliverTheNext480pSegment(StreamSession session) {
    segmentStore.addSegment(session.getRegistration(), "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep a running variant that a playlist served again lists first when a request for"
          + " the played variant arrives after it")
  void shouldKeepTheRunningTopKeptVariantWhenARequestForThePlayedVariantArrivesAfterThePlaylist() {
    // An initialization request starts 360p in the last of the workers' 3 job slots, so the
    // playlist served again starts nothing. A request for 480p's next segment, sent before the
    // player read that playlist, must not free 360p's slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that a playlist served again started when the player's first segment,"
          + " requested before that playlist, is delivered after it")
  void shouldKeepThePlaylistsStartedVariantWhenTheFirstSegmentRequestedBeforeItIsDelivered() {
    // While the player's request for 480p's first segment waits, a playlist served again starts
    // 360p in the last of the workers' 3 job slots. The delivery must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    var registration = session.getRegistration();
    var firstRequest =
        producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s");
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    producerLifecycle.completeVariantSwitch(firstRequest);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should replace a variant's dead job attempt in the place of the variant that a playlist"
          + " served again started when the player asks for its initialization segment again")
  void shouldReplaceADeadJobAttemptInThePlaceOfThePlaylistsVariantWhenThePlayerRetriesInit() {
    // The played 480p takes one of the workers' 2 job slots. 720p, from the playlist read before
    // the budget was on, ends without its initialization segment. The playlist served again starts
    // 360p in the free slot, so 720p's replacement can run only in 360p's place.
    transcodeExecutor.limitJobSlots(2);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(transcodeExecutor.availableSlots()).isZero();
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to replace the dead job attempt of the"
          + " running variant that a playlist served again keeps when a new viewer asks for its"
          + " initialization segment again")
  void shouldStopAnotherSessionsLeftVariantToReplaceTheKeptVariantWhenANewViewerRetriesItsInit() {
    // The worker runs at most 2 encodes. Creation starts 480p, the player's initialization request
    // starts 360p, and the playlist keeps 360p. Both job attempts end. Another viewer's left 480p
    // and requested 1080p, over the local network, then fill the worker.
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 2);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    transcodeExecutor.markDead(registration.streamSessionId(), "360p");
    var switching = switchTo1080p(createLocalNetworkSession());
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "360p", "360p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(switching.runningVariants()).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to replace the dead job attempt of the"
          + " first-listed variant that took the place of the variant that creation started when a"
          + " new viewer asks for its initialization segment again")
  void shouldStopAnotherLeftVariantToReplaceTheVariantThatTookCreationsPlaceWhenInitIsRetried() {
    // Creation starts 360p, but the first playlist lists 480p first again. Another viewer's two
    // variants take the rest of the worker's 3 job slots, so 480p starts in 360p's place. 480p's
    // job attempt ends, and the worker then refuses a third encode at its maximum.
    transcodeExecutor.limitJobSlots(3);
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var registration = session.getRegistration();
    service.endStreamSession(copy.getRegistration());
    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    var switching = switchTo1080p(createLocalNetworkSession());
    producerLifecycle.prepareRequestedVariant(registration, "480p", "480p/init.mp4");
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    transcodeExecutor.markDead(registration.streamSessionId(), "480p");
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 2);
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "480p", "480p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(switching.runningVariants()).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to replace the dead job attempt of the"
          + " lower variant that creation started in place of the copy when a new viewer asks for"
          + " its initialization segment")
  void shouldStopAnotherLeftVariantForTheLowerVariantThatCreationStartedWhenItsInitIsRequested() {
    // The budget leaves out the copy, so creation starts 720p, and its job attempt ends. Another
    // viewer's left 480p and requested 1080p, over the local network, then fill the worker.
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 2);
    var registration = createCopyThatTheUploadBudgetLeavesOut().getRegistration();
    transcodeExecutor.markDead(registration.streamSessionId(), "720p");
    probeResults.setDefaultProbe(encodedSourceProbe());
    var switching = switchTo1080p(createLocalNetworkSession());
    storeFirstSegmentsAsEachLadderVariantStarts();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(switching.runningVariants()).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should start the variant whose initialization segment the player requests in the place of"
          + " the variant that a playlist served again started when no job slot is free")
  void shouldStartTheRequestedInitVariantInThePlaylistsVariantsPlaceWhenNoJobSlotIsFree() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // 360p takes the last of the workers' 3 job slots after the player played 480p. From the
    // playlist it read before the budget was on, the player picks 720p instead.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the variant that took the place of a playlist's variant when a request for the"
          + " played variant arrives after it")
  void shouldKeepTheVariantThatTookThePlaylistsPlaceWhenARequestForThePlayedVariantArrivesAfter() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    // 720p takes the job slot of the 360p that a playlist served again started. A request for
    // 480p's next segment, sent before the player read that playlist, must not free that slot.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));

    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var competingEncode = service.createSession(localNetworkEncode());

    assertThat(competingEncode)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start a third variant whose initialization segment the player requests in the place"
          + " of the variant that took the place of a playlist's variant when no job slot is free")
  void shouldStartAThirdVariantInThePlaceOfTheOneThatTookThePlaylistsPlaceWhenNoSlotIsFree() {
    var registration = playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot();

    var delivery = coordinator.deliver(registration, "1080p", "1080p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the variant that took the place of a playlist's variant when the player asks for"
          + " a third variant's initialization segment after it requested a media segment of the"
          + " variant that took the place")
  void shouldKeepTheVariantThatTookThePlaylistsPlaceWhenThePlayerRequestedItsMediaSegment() {
    var registration = playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment1.m4s");

    var delivery = coordinator.deliver(registration, "1080p", "1080p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop the variant that a playlist served again started when the player switches to it"
          + " and then to a third variant")
  void shouldStopThePlaylistsStartedVariantWhenThePlayerSwitchesToItAndThenToAThirdVariant() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "360p", "360p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var delivery = coordinator.deliver(registration, "720p", "720p/segment2.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, "720p")).isTrue();
  }

  // The player plays 480p, and another encode takes one of the workers' 3 job slots. The playlist
  // starts 360p in the last one, and the player's initialization request then starts 720p there.
  private StreamSessionRegistration playWhile720pTakesThePlaceOfAPlaylists360pInTheLastJobSlot() {
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    assertThat(coordinator.deliver(registration, "720p", "720p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.availableSlots()).isZero();
    return registration;
  }

  @Test
  @DisplayName(
      "Should keep the variant that the upload budget started for another stream session when a"
          + " player requests an initialization segment and no job slot is free")
  void shouldKeepAnotherSessionsStartedVariantWhenAnInitializationRequestFindsNoFreeJobSlot() {
    // The budget leaves room for 360p alone, so creation starts it for one viewer. The asking
    // viewer's first-listed 480p, over the local network, takes the last of the 2 job slots.
    storeFirstSegmentsAsEachLadderVariantStarts();
    transcodeExecutor.limitJobSlots(2);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var other = createEncodeSession();
    var registration = createLocalNetworkSession().getRegistration();
    assertThat(transcodeExecutor.availableSlots()).isZero();

    var delivery = coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
    assertThat(transcodeExecutor.isRunning(other.getRegistration(), "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the played variant running when the player asks for another variant's"
          + " initialization segment after it switched to the running variant that a playlist"
          + " served again lists first")
  void shouldKeepThePlayedVariantWhenAnotherVariantsInitFollowsASwitchToTheRunningKeptVariant() {
    // The player requests a 360p segment, and a playlist served again leaves out 480p and keeps
    // 360p. The player receives the segment, so 480p stops and another encode takes its slot, the
    // last of 3. From the playlist it read before the budget was on, the player asks for 720p.
    transcodeExecutor.limitJobSlots(3);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    accepted(service.createSession(localNetworkEncode()));
    var switchDown =
        producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");
    producerLifecycle.completeVariantSwitch(switchDown);
    accepted(service.createSession(localNetworkEncode()));
    storeFirstSegmentsAsEachLadderVariantStarts();

    coordinator.deliver(registration, "720p", "720p/init.mp4");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the top kept variant has a job attempt that does"
          + " not run as the playlist is served")
  void shouldListTheFirstListedVariantWhenTheTopKeptVariantHasAJobAttemptThatDoesNotRun() {
    // The job attempt that creation started ends, and recovery replaces it, not a start. So the
    // playlist served again lists every variant.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when the top kept variant's job"
          + " attempt has stored its last segment")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenTheTopKeptVariantsJobAttemptCompleted() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    var started = transcodeExecutor.getStartedRequests().getLast();

    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    assertThat(transcodeExecutor.getStartedRequests().getLast()).isEqualTo(started);
  }

  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when every job slot is taken after"
          + " the kept variant's job attempt has stored its last segment")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenEverySlotIsTakenAfterTheKeptOneCompleted() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    transcodeExecutor.limitJobSlots(0);

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  // The finished job attempt never stored the segment that the player now requests.
  @Test
  @DisplayName(
      "Should list every variant when the kept variant has completed and then failed for want of a"
          + " job slot")
  void shouldListEveryVariantWhenTheKeptVariantHasCompletedAndThenFailedForWantOfAJobSlot() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));
    transcodeExecutor.limitJobSlots(0);
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");

    coordinator.deliver(session.getRegistration(), "360p", "360p/segment0.m4s");

    assertThat(session.getVariantHandle("360p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  // The worker's report about the job attempt before a seek arrives after the newer one's.
  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when an earlier job attempt of"
          + " the completed variant reports its end late")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenAnEarlierJobAttemptReportsItsEndLate() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, UUID.randomUUID()));

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static CompletedJobAttempt completionOf360p(StreamSession session, UUID jobAttemptId) {
    return CompletedJobAttempt.builder()
        .registration(session.getRegistration())
        .jobAttemptId(jobAttemptId)
        .variantLabel("360p")
        .sourceEndedEarly(Optional.empty())
        .build();
  }

  // ADR 0104: a suspended stream session does not count, so the budget leaves its playlist whole.
  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session is suspended and its"
          + " first-listed variant does not fit the upload budget")
  void shouldListEveryVariantAndStartNoneWhenASuspendedSessionsFirstListedVariantDoesNotFit() {
    // The budget leaves room for 360p alone, which has had no job attempt.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(session.isSuspended()).isTrue();
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session was suspended after one of"
          + " its variants failed")
  void shouldListEveryVariantAndStartNoneWhenTheSessionWasSuspendedAfterAVariantFailed() {
    // The budget leaves room for 360p alone, which has had no job attempt.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    var failing = producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(session.getStreamSessionId(), "720p");
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    producerLifecycle.recoverResolved(failing);
    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX);
    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant when the stream session is suspended and only variants above its"
          + " first-listed variant do not fit the upload budget")
  void shouldListEveryVariantWhenOnlyVariantsAboveASuspendedSessionsFirstListedOneDoNotFit() {
    // The budget leaves room for the first-listed 480p, and not for 720p or 1080p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(10);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when a suspension comes after the upload budget"
          + " left variants out and before the top kept variant starts")
  void shouldListEveryVariantAndStartNoneWhenASuspensionComesBeforeTheTopKeptVariantStarts() {
    // Serving the playlist first takes the session mutex to start 360p.
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    mutex.beforeThisThreadsNextLock(
        () -> producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX));

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(session.isSuspended()).isTrue();
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"480p/init.mp4", "480p/segment1.m4s"})
  @DisplayName(
      "Should start the top kept variant again when the player resumes only the played variant"
          + " after a suspension")
  void shouldStartTheTopKeptVariantAgainWhenThePlayerResumesOnlyThePlayedVariant(String resuming) {
    // The budget leaves room for 360p alone. The suspension ends the job attempts of the played
    // 480p and of the 360p that the playlist started, and the player's request resumes only 480p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX);
    storeFirstSegmentsAsEachLadderVariantStarts();
    assertThat(coordinator.deliver(registration, "480p", resuming))
        .isInstanceOf(SegmentDelivery.Ready.class);

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start no variant when it serves a playlist that the upload budget leaves whole")
  void shouldStartNoVariantWhenItServesAPlaylistThatTheUploadBudgetLeavesWhole() {
    // 80% of 20 Mb/s leaves room for every variant, so the playlist lists every variant and only
    // 480p, started with the stream session, runs.
    setInternetUploadMegabitsPerSecond(20);
    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the top kept variant cannot start as the playlist"
          + " is served")
  void shouldListTheFirstListedVariantWhenTheTopKeptVariantCannotStartAsThePlaylistIsServed() {
    // The encode starts its first-listed 480p while the budget is off. The budget would then leave
    // out 480p, but no worker takes the 360p job.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    setInternetUploadMegabitsPerSecond(8);
    transcodeExecutor.failUntargetedStarts();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the only variant that the upload budget keeps"
          + " failed on its hardware encoder")
  void shouldListTheFirstListedVariantWhenTheOnlyKeptVariantFailedOnItsHardwareEncoder() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy, which keeps only 360p, whose hardware
    // encoder failed in this stream session.
    var session = playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed();

    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should not start a variant again when its hardware encoder failed and the upload budget keeps"
          + " only that variant in a served playlist")
  void shouldNotStartAVariantAgainWhenItsHardwareEncoderFailedAndTheBudgetKeepsOnlyIt() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy, which keeps only 360p.
    var session = playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed();
    setInternetUploadMegabitsPerSecond(8);

    listedVariants(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should keep the running variant in the playlist when every variant that the upload budget"
          + " keeps failed on its hardware encoder")
  void shouldKeepTheRunningVariantInThePlaylistWhenEveryKeptVariantFailedOnItsHardwareEncoder() {
    // The player switches to 720p. The hardware encoders of the left 480p and of 360p, which an
    // initialization request started, fail before 720p's first segment stops both. 80% of 10 Mb/s
    // then leaves 3 Mb/s beside the active copy, which keeps only 480p and 360p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment1.m4s");
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "480p");
    transcodeExecutor.failHardwareEncoder(registration, "360p");
    segmentStore.addSegment(registration, "720p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "720p", "720p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).containsOnlyKeys("720p");

    setInternetUploadMegabitsPerSecond(10);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  // The player plays the encode's first-listed 480p beside a copy that counts at 5 Mb/s. Its
  // initialization request started 360p, whose hardware encoder failed, and its next request of
  // 480p stopped 360p.
  private StreamSession playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed() {
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "360p");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandle("360p")).isEmpty();
    return session;
  }

  @Test
  @DisplayName(
      "Should leave the copy out of a served playlist when the top variant that the upload budget"
          + " keeps failed on its hardware encoder and a lower kept variant can start")
  void shouldLeaveTheCopyOutWhenTheTopKeptVariantFailedOnItsHardwareEncoderAndALowerOneCanStart() {
    var session = playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed();

    assertThat(listedVariants(session)).isNotEmpty().doesNotContain("stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should start the next variant that the upload budget keeps for a served playlist when the"
          + " top kept variant failed on its hardware encoder")
  void shouldStartTheNextKeptVariantForAServedPlaylistWhenTheTopKeptVariantFailedOnItsEncoder() {
    var session = playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed();

    listedVariants(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("720p", "480p");
  }

  // 80% of 11 Mb/s leaves 3.8 Mb/s beside the active copy. So the budget leaves this 5 Mb/s copy
  // out, and creation starts 720p (3.125 Mb/s). Its hardware encoder fails, and the player's
  // request of a stored 480p segment stops it.
  private StreamSession playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    transcodeExecutor.failHardwareEncoder(registration, "720p");
    segmentStore.addSegment(registration, "480p/segment0.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).isEmpty();
    return session;
  }

  @ParameterizedTest(name = "container bitrate {0} b/s")
  @ValueSource(longs = {0, 10_000_000})
  @DisplayName(
      "Should count a direct-play stream session at its measured average when the bitrate scan has"
          + " run")
  void shouldCountADirectPlayAtItsMeasuredAverageWhenTheBitrateScanHasRun(long containerBitrate) {
    // The scan measured 4,500,000,000 bytes over 2 hours, a 5 Mb/s average. 80% of 9 Mb/s leaves
    // 2.2 Mb/s, room for 480p (1.625 Mb/s). An unknown container bitrate would leave room for every
    // variant, and a 10 Mb/s one only for the lowest.
    measureAtFiveMegabits(directPlayableProbeBuilder().bitrate(containerBitrate).build());
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @ParameterizedTest(name = "container bitrate {0} b/s")
  @ValueSource(longs = {0, 10_000_000})
  @DisplayName("Should count a copy at its measured average when the bitrate scan has run")
  void shouldCountACopyAtItsMeasuredAverageWhenTheBitrateScanHasRun(long containerBitrate) {
    // ADR 0104: a copy counts at its measured average, 5 Mb/s here. 80% of 9 Mb/s leaves 2.2 Mb/s,
    // room for 480p (1.625 Mb/s). An unknown container bitrate would leave room for every variant,
    // and a 10 Mb/s one only for the lowest.
    measureAtFiveMegabits(defaultProbeBuilder().bitrate(containerBitrate).build());
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    assertThat(copy.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should keep only the lowest variant when a direct-play stream session's measured average is"
          + " too large to count")
  void shouldKeepOnlyTheLowestVariantWhenADirectPlaysMeasuredAverageIsTooLargeToCount() {
    // A worker may report these sizes for a damaged file. Over the source's 1 ms they average more
    // bits per second than a long holds. A failed count would fail every other viewer's playlist.
    measure(
        directPlayableProbeBuilder().bitrate(0).duration(Duration.ofMillis(1)).build(),
        largestMeasuredStream(0),
        largestMeasuredStream(1));
    var directPlay =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    assertThat(directPlay.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    setInternetUploadMegabitsPerSecond(10_000);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should keep only the lowest variant when the averages of two direct plays are too large to"
          + " add up")
  void shouldKeepOnlyTheLowestVariantWhenTwoDirectPlaysAreTooLargeToAddUp() {
    measure(
        directPlayableProbeBuilder().bitrate(0).duration(Duration.ofMillis(1)).build(),
        largestMeasuredStream(0),
        largestMeasuredStream(1));
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(10_000);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  // A fixed-quality encode that its client reached over the local network: it takes a worker job
  // slot and does not count against the upload budget.
  private CreateStreamSessionCommand localNetworkEncode() {
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .options(StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build())
        .networkRoute(NetworkRoute.LOCAL_NETWORK)
        .build();
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its container bitrate when the bitrate scan did"
          + " not measure every video stream")
  void shouldCountADirectPlayAtItsContainerBitrateWhenTheScanDidNotMeasureEveryVideoStream() {
    // Direct play also sends the second video stream. Counted at its 10 Mb/s container bitrate, it
    // leaves nothing of 80% of 11 Mb/s.
    var unmeasured = ProbeFixture.videoStreamBuilder(directPlayableProbe()).index(2).build();
    directPlayWithTwoMeasuredStreams(measuredStreamsAnd(unmeasured).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its measured average when the bitrate scan"
          + " measured every video stream but no subtitle stream")
  void shouldCountADirectPlayAtItsMeasuredAverageWhenTheScanMeasuredNoSubtitleStream() {
    // ADR 0104 asks for measurements of every video stream. Counted at the measured 5 Mb/s, the
    // direct play leaves 3.8 Mb/s of 80% of 11 Mb/s.
    directPlayWithTwoMeasuredStreams(
        measuredStreamsAnd(SubtitleProbeFixture.subtitleStream(2, "subrip", "en")).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly("480p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its container bitrate when its source lasts"
          + " less than a millisecond")
  void shouldCountADirectPlayAtItsContainerBitrateWhenItsSourceLastsLessThanAMillisecond() {
    // The measured average divides by whole milliseconds. A failed count would fail the playlists
    // of every other viewer.
    var subtitles = SubtitleProbeFixture.subtitleStream(2, "subrip", "en");
    directPlayWithTwoMeasuredStreams(
        measuredStreamsAnd(subtitles).duration(Duration.ofNanos(500_000)).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static MediaProbe.MediaProbeBuilder measuredStreamsAnd(StreamInfo third) {
    return directPlayableProbeBuilder()
        .bitrate(10_000_000L)
        .streams(
            List.of(
                ProbeFixture.videoStreamBuilder(directPlayableProbe()).build(),
                ProbeFixture.audioStreamBuilder("aac").index(1).channels(OptionalInt.of(2)).build(),
                third));
  }

  private void directPlayWithTwoMeasuredStreams(MediaProbe source) {
    measureAtFiveMegabits(source);
    var directPlay =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    assertThat(directPlay.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  // The scan measured 4.5 Mb/s of video and 0.5 Mb/s of audio over 2 hours in the source's first
  // two streams.
  private void measureAtFiveMegabits(MediaProbe source) {
    measure(
        source,
        StreamMeasurementFixture.measuredStreamBuilder(0, 4_050_000_000L)
            .measuredDuration(7_200_000)
            .build(),
        StreamMeasurementFixture.measuredStreamBuilder(1, 450_000_000L)
            .measuredDuration(7_200_000)
            .build());
  }

  private void measure(MediaProbe source, MeasuredStream... streams) {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbeBuilder(source)
            .streamMeasurements(
                Optional.of(
                    new StreamMeasurements(StreamMeasurementSource.SAMPLE_TABLE, List.of(streams))))
            .build());
  }

  // As many keyframe intervals as a worker may report for a file by default, each at the most bytes
  // that one interval can hold.
  private static MeasuredStream largestMeasuredStream(int streamIndex) {
    var intervalBytes = KeyframeIntervalCounts.ofUnsigned(150_000, _ -> (int) 0xFFFF_FFFFL);
    return StreamMeasurementFixture.measuredStreamBuilder(streamIndex, 1)
        .measuredBytes(intervalBytes.total())
        .keyframeIntervalBytes(intervalBytes)
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.ofUnsigned(150_000, _ -> 1))
        .measuredDuration(1)
        .build();
  }

  // A 1080p HEVC source that the H.264 client cannot play, so Auto encodes it. Its playlist lists
  // 480p (1.625 Mb/s with audio) first, then 1080p (5.125 Mb/s), 720p (3.125 Mb/s) and 360p
  // (0.925 Mb/s) (ADR 0008).
  private static MediaProbe encodedSourceProbe() {
    return defaultProbeBuilder().videoCodec("hevc").build();
  }

  // Its client reached the server over the local network, so the budget leaves its playlist whole.
  private StreamSession createLocalNetworkSession() {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
  }

  private StreamSession createEncodeSession() {
    probeResults.setDefaultProbe(encodedSourceProbe());
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  // A copy that counts at its 5 Mb/s average once the upload budget is on, and an Auto encode whose
  // player plays its first-listed 480p.
  private StreamSession playFirstListedEncodeBesideAnActiveCopy() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    segmentStore.addSegment(session.getRegistration(), "480p/segment0.m4s", new byte[] {1});
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    return session;
  }

  // A request of a ladder variant whose job attempt started answers at once, and a request of one
  // that did not start answers as unrecoverable.
  private void storeFirstSegmentsAsEachLadderVariantStarts() {
    transcodeExecutor.afterEachStart(request -> {
      if (request.variantLabel().equals(StreamSession.defaultVariant())) {
        return;
      }

      var variant = request.variantLabel() + "/";
      segmentStore.addSegment(request.registration(), variant + "init.mp4", new byte[] {1});
      segmentStore.addSegment(
          request.registration(),
          variant + "segment" + request.startSequenceNumber() + ".m4s",
          new byte[] {1});
      transcodeExecutor
          .heldSegmentRequests()
          .wakeVariant(request.registration(), request.variantLabel());
    });
  }

  private void storeAsEachVariantStarts(
      StreamSessionRegistration registration, String segmentName) {
    transcodeExecutor.afterEachStart(request -> {
      segmentStore.addSegment(registration, segmentName, new byte[] {1});
      transcodeExecutor.heldSegmentRequests().wakeVariant(registration, request.variantLabel());
    });
  }

  private double internetStreamsBitrate() {
    return meters.get("streamarr.streaming.internet_streams_bitrate").gauge().value();
  }

  private double activeStreams(String networkRoute) {
    return meters
        .get("streamarr.streaming.active_streams")
        .tag("network_route", networkRoute)
        .gauge()
        .value();
  }

  private double withheldVariants() {
    return meters.get("streamarr.streaming.upload_budget_withheld_variants").counter().count();
  }

  private static String codecsAttribute(String streamInf) {
    var matcher = CODECS_ATTRIBUTE.matcher(streamInf);
    assertThat(matcher.find()).as("CODECS in %s", streamInf).isTrue();
    return matcher.group(1);
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    accepted(
        serverSettings.changeUploadBudget(
            AuthenticatedIdentityFixture.accountScopedBuilder().build(),
            Optional.of(megabitsPerSecond)));
  }

  private void turnTheUploadBudgetOff() {
    accepted(
        serverSettings.changeUploadBudget(
            AuthenticatedIdentityFixture.accountScopedBuilder().build(), Optional.empty()));
  }

  private List<String> listedVariants(StreamSession session) {
    return new HlsPlaylistService(streamingProperties(), uploadBudget)
        .generateMultivariantPlaylist(session, "t")
        .lines()
        .filter(line -> !line.startsWith("#"))
        .map(line -> line.substring(0, line.indexOf('?')))
        .toList();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should copy the video alone when an Auto copy without lower variants fits what the upload"
          + " budget leaves")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsFitsTheRemainingShare(
      LoneCopy lone) {
    // 80% of 20 Mb/s leaves 11 Mb/s beside the active copy's 5 Mb/s average, room for this copy's
    // 5 Mb/s average.
    playACopyUnderAnUploadBudgetOf(20);

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video alone when an Auto copy without lower variants equals what the upload"
          + " budget leaves")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsEqualsTheRemainingShare() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy's 5 Mb/s average, exactly this copy's.
    playACopyUnderAnUploadBudgetOf(10);
    var lone =
        new LoneCopy(
            "a 3 Mb/s HDR10 copy",
            hdr10HevcProbe().toBuilder().bitrate(3_000_000).build(),
            pqDeclaration());

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThatItCopiesTheVideoAlone(session);
  }

  // ADR 0104: the budget never replaces the copy in Original, and a copy in a fixed quality plays
  // over the budget.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "FULL_HD_1080P"})
  @DisplayName(
      "Should copy the video over the upload budget when the viewer chose Original or a fixed"
          + " quality")
  void shouldCopyTheVideoOverTheUploadBudgetWhenTheViewerChoseOriginalOrAFixedQuality(
      VideoQuality chosen) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(hdr10Copy(), chosen);

    assertThatItCopiesTheVideoAlone(session);
    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should copy the video alone when the client of an Auto copy without lower variants reached"
          + " the server over the local network")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsPlaysOnTheLocalNetwork() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(hdr10Copy()).networkRoute(NetworkRoute.LOCAL_NETWORK).build()));

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video beside its lower variants when the upload budget leaves no room for an"
          + " Auto copy that lists them")
  void shouldCopyTheVideoBesideItsLowerVariantsWhenTheBudgetLeavesNoRoomForTheCopy() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // An encode needs a known output frame rate (#446), so no encode can take this copy's place.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget when the source of an Auto copy without lower"
          + " variants states no frame rate")
  void shouldCopyTheVideoOverTheUploadBudgetWhenTheSourceStatesNoFrameRate() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video and start no job attempt when an Auto copy without lower variants over"
          + " the upload budget starts at its media end")
  void shouldCopyTheVideoAndStartNothingWhenACopyOverTheBudgetStartsAtItsMediaEnd() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var lone = hdr10Copy();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(lone)
                    .startPosition(Optional.of(lone.source().mediaEnd()))
                    .build()));

    assertThatItCopiesTheVideoAlone(session);
    assertThat(startedVariantsOf(session)).isEmpty();
  }

  // The encode's playlist lists 360p alone, the only variant that fits, and creating the stream
  // session starts it.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should play an encode of Auto's ladder when an Auto copy without lower variants exceeds what"
          + " the upload budget leaves")
  void shouldPlayAnEncodeWhenAnAutoCopyWithoutLowerVariantsExceedsTheRemainingShare(LoneCopy lone) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    assertThat(startedVariantsOf(session)).containsExactly("360p");
    assertThat(service.getAllSessions()).contains(session);
  }

  @Test
  @DisplayName(
      "Should start the encode at the viewer's position when it plays in place of an Auto copy over"
          + " the upload budget")
  void shouldStartTheEncodeAtTheViewersPositionWhenItPlaysInPlaceOfACopyOverTheBudget() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(hdr10Copy())
                    .startPosition(Optional.of(Duration.ofSeconds(65)))
                    .build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .singleElement()
        .satisfies(started -> {
          assertThat(started.variantLabel()).isEqualTo("360p");
          assertThat(started.startSequenceNumber()).isEqualTo(10);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should name the upload budget as the decision reason when an encode plays in place of an"
          + " Auto copy over it")
  void shouldNameTheUploadBudgetWhenAnEncodePlaysInPlaceOfACopyOverIt(LoneCopy lone) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
  }

  // After a failed Dolby Vision copy, only the copy with Dolby Vision stripped may play. The worker
  // delivers that copy, and not the one that keeps Dolby Vision.
  @Test
  @DisplayName(
      "Should name the upload budget as the only decision reason when an encode plays in place of a"
          + " copy over it that strips Dolby Vision")
  void shouldNameOnlyTheUploadBudgetWhenAnEncodePlaysInPlaceOfACopyThatStripsDolbyVision() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var command =
        loneCopyCommand(dolbyVisionCopy())
            .videoFormatConstraint(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
            .build();
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_DOLBY_VISION))
                .build()));

    var session = accepted(service.createSession(command));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
  }

  // The encode keeps the copy's PQ. The Dolby Vision copy stays alone beside an H.265 encoder that
  // writes PQ, and the HDR10 H.265 copy beside an AV1 one, whose codec family is not the copy's.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesBesideAnHdrEncoder")
  @DisplayName(
      "Should keep the copy's HDR when an encode plays in place of an Auto copy over the upload"
          + " budget and a worker writes an HDR encode that the client plays")
  void shouldKeepTheCopysHdrWhenAWorkerWritesAnHdrEncodeThatTheClientPlays(
      CopyBesideAnHdrEncoder beside) {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, beside.encoders());
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(beside.copy(), VideoQuality.AUTO);

    assertThatItEncodesInPq(session, beside.hdrCodecFamily());
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  // An SDR encode's 360p averages as much, so giving HDR up would not bring the stream within the
  // share.
  @Test
  @DisplayName(
      "Should keep the copy's HDR at the lowest variant when an encode plays in place of an Auto"
          + " copy over the upload budget and none of its variants fits")
  void shouldKeepTheCopysHdrAtTheLowestVariantWhenNoVariantOfTheEncodeFitsTheShare() {
    // 80% of 7 Mb/s leaves 0.6 Mb/s beside the active copy, less than 360p (0.925 Mb/s average).
    var beside = dolbyVisionCopyBesideAnH265PqEncoder();
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, beside.encoders());
    playACopyUnderAnUploadBudgetOf(7);

    var session = createLoneCopySession(beside.copy(), VideoQuality.AUTO);

    assertThatItEncodesInPq(session, "hevc");
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should encode 8-bit SDR when an encode plays in place of an HDR10 Auto copy over the upload"
          + " budget and no worker writes PQ")
  void shouldEncodeEightBitSdrWhenAnEncodePlaysInPlaceOfAnHdr10CopyAndNoWorkerWritesPq() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
  }

  // ADR 0104: when no encode can start, the copy plays over the budget. Stopping the left variant
  // would free a job slot for the encode.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget and keep another stream session's left variant"
          + " when no job slot is free for an encode")
  void shouldCopyOverTheBudgetAndKeepALeftVariantWhenNoJobSlotIsFreeForAnEncode() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264()));
    var switching = switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy();
    transcodeExecutor.limitJobSlots(ExecutionTargetId.LOCAL, 2);

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThatItPlaysTheCopyAlone(session);
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should copy the video over the upload budget and keep another stream session's left variant"
          + " when another start takes the last job slot after the server chose the encode")
  void shouldCopyOverTheBudgetAndKeepALeftVariantWhenAnotherStartTakesTheEncodesJobSlot() {
    var switching = switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy();
    transcodeExecutor.limitJobSlots(3);
    transcodeExecutor.runAfterNextDecisionEncoderRead(() -> transcodeExecutor.limitJobSlots(2));

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThatItPlaysTheCopyAlone(session);
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should copy the video over the upload budget when the last worker that encodes stops offering"
          + " its encoder after the server chose the encode")
  void shouldCopyOverTheBudgetWhenTheLastEncoderLeavesAfterTheServerChoseTheEncode() {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264()));
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    transcodeExecutor.runAfterNextDecisionEncoderRead(
        () -> transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of()));

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThatItPlaysTheCopyAlone(session);
  }

  // The audio ends at 10 seconds. The copy's segment that holds its last sample ends at 13 seconds,
  // and the encode's at 12.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget when an encode would end before the viewer's"
          + " position")
  void shouldCopyOverTheBudgetWhenAnEncodeWouldEndBeforeTheViewersPosition() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var audioEndsFirst = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build();
    var source =
        hdr10HevcProbe().toBuilder()
            .duration(audioEndsFirst.duration())
            .keyframes(audioEndsFirst.keyframes())
            .streams(
                List.of(
                    ProbeFixture.videoStreamBuilder(hdr10HevcProbe())
                        .endTime(Optional.of(audioEndsFirst.duration()))
                        .build(),
                    audioEndsFirst.audioStreams().getFirst()))
            .build();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(new LoneCopy("an HDR10 copy", source, pqDeclaration()))
                    .startPosition(Optional.of(Duration.ofMillis(12_500)))
                    .build()));

    assertThat(session.getMediaEnd()).isEqualTo(Duration.ofSeconds(13));
    assertThatItPlaysTheCopyAlone(session);
  }

  @Test
  @DisplayName(
      "Should start nothing when the stream session ends after the server chose the encode that plays"
          + " in place of its copy")
  void shouldStartNothingWhenTheStreamSessionEndsAfterTheServerChoseTheEncode() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var command = loneCopyCommand(hdr10Copy()).build();
    var registration = command.registration();
    transcodeExecutor.runAfterNextDecisionEncoderRead(() -> service.endStreamSession(registration));

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(runtimeRegistry.find(registration)).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::registration)
        .doesNotContain(registration);
  }

  // Each start counts the other's copy, as two overlapping starts of an encode do. Without that,
  // both would play their 5 Mb/s copy to the end under a 6.4 Mb/s share.
  @Test
  @DisplayName(
      "Should play an encode for both viewers when a second Auto copy without lower variants starts"
          + " before the first start reads the upload budget")
  void shouldPlayAnEncodeForBothViewersWhenTheirCopiesStartAtTheSameTime() {
    var second = new AtomicReference<Outcome<StreamSession, CreateStreamSessionRejection>>();
    var secondCommand = loneCopyCommand(hdr10Copy()).build();
    runtimeRegistry =
        registryThatRunsAfterTheNextRegistration(
            () -> second.set(createSessionOnAnotherThread(secondCommand)));
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    setInternetUploadMegabitsPerSecond(8);

    var first = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(List.of(first, accepted(second.get())))
        .extracting(session -> session.getTranscodeDecision().transcodeMode().copiesVideo())
        .containsExactly(false, false);
  }

  private void assertThatItEncodesInPq(StreamSession session, String codecFamily) {
    var decision = session.getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.videoCodecFamily()).isEqualTo(codecFamily);
    assertThat(decision.videoEncodeFormat()).isEqualTo(EncodeFormat.hdr(VideoRange.PQ));
  }

  private void assertThatItPlaysTheCopyAlone(StreamSession session) {
    assertThatItCopiesTheVideoAlone(session);
    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
    assertThat(startedVariantsOf(session)).containsExactly(StreamSession.defaultVariant());
    assertThat(service.getAllSessions()).contains(session);
  }

  // The other viewer's 1080p counts at 5.125 Mb/s, and its left 480p runs beside it.
  private HeldSwitch switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy() {
    var switching = switchTo1080p(createEncodeSession());
    setInternetUploadMegabitsPerSecond(8);
    return switching;
  }

  private void assertThatItCopiesTheVideoAlone(StreamSession session) {
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants()).isEmpty();
  }

  private List<String> startedVariantsOf(StreamSession session) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(started -> started.registration().equals(session.getRegistration()))
        .map(TranscodeRequest::variantLabel)
        .toList();
  }

  // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy's 5 Mb/s average: too little for another
  // 5 Mb/s copy, and enough for an encode's 360p (0.925 Mb/s average).
  private void playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother() {
    playACopyUnderAnUploadBudgetOf(8);
  }

  private void playACopyUnderAnUploadBudgetOf(int megabitsPerSecond) {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  // Copies of a 5 Mb/s HDR10 source that Auto lists without lower variants: no encoder here writes
  // H.265 in PQ, and no encode writes Dolby Vision (ADR 0013).
  static Stream<LoneCopy> copiesWithoutLowerVariants() {
    return Stream.of(hdr10Copy(), dolbyVisionCopy());
  }

  static Stream<CopyBesideAnHdrEncoder> copiesBesideAnHdrEncoder() {
    return Stream.of(
        dolbyVisionCopyBesideAnH265PqEncoder(),
        new CopyBesideAnHdrEncoder(
            new LoneCopy(
                "an HDR10 H.265 copy beside an AV1 encoder that writes PQ",
                hdr10HevcProbe(),
                pqDeclarationWithAv1()),
            List.of(libx264(), writingPq(libsvtav1())),
            "av1"));
  }

  private static CopyBesideAnHdrEncoder dolbyVisionCopyBesideAnH265PqEncoder() {
    return new CopyBesideAnHdrEncoder(
        dolbyVisionCopy(), List.of(libx264(), writingPq(libx265())), "hevc");
  }

  private record CopyBesideAnHdrEncoder(
      LoneCopy copy, List<WorkerVerifiedEncoder> encoders, String hdrCodecFamily) {

    @Override
    public String toString() {
      return copy.toString();
    }
  }

  private static ClientCapabilityDeclaration pqDeclarationWithAv1() {
    var sdrAndPq = List.of(CompatibleBase.SDR, CompatibleBase.PQ);
    return declarationBuilderFor(H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder().compatibleBases(sdrAndPq).build(),
                av1EntryBuilder().compatibleBases(sdrAndPq).build()))
        .build();
  }

  private static WorkerVerifiedEncoder writingPq(WorkerVerifiedEncoder encoder) {
    return encoder.withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ));
  }

  private static FakeRuntimeStreamSessionRegistry registryThatRunsAfterTheNextRegistration(
      Runnable action) {
    var afterNextRegistration = new AtomicReference<>(action);
    return new FakeRuntimeStreamSessionRegistry() {
      @Override
      public boolean register(StreamSession session) {
        var registered = super.register(session);
        Optional.ofNullable(afterNextRegistration.getAndSet(null)).ifPresent(Runnable::run);
        return registered;
      }
    };
  }

  private static LoneCopy hdr10Copy() {
    return new LoneCopy("an HDR10 copy", hdr10HevcProbe(), pqDeclaration());
  }

  private static LoneCopy dolbyVisionCopy() {
    return new LoneCopy("a Dolby Vision copy", profile81HevcProbe(), profile81Declaration());
  }

  private record LoneCopy(String name, MediaProbe source, ClientCapabilityDeclaration declaration) {

    @Override
    public String toString() {
      return name;
    }
  }

  private StreamSession createLoneCopySession(LoneCopy lone, VideoQuality quality) {
    return accepted(
        service.createSession(
            loneCopyCommand(lone)
                .options(StreamingOptions.builder().quality(quality).build())
                .build()));
  }

  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder loneCopyCommand(
      LoneCopy lone) {
    probeResults.setDefaultProbe(lone.source());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                .build()));
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .capabilityDeclaration(lone.declaration());
  }

  // The copy stores its segments at the stream session's root, not under its label. Its segment 0
  // shows that its attempt reaches segment 4 without a relocation, so it keeps running even when
  // no worker has room for the lower variant.
  @Test
  @DisplayName(
      "Should keep the copy running when the player requests a lower variant's segment that the"
          + " copy reaches without a relocation")
  void shouldKeepTheCopyRunningWhenThePlayerRequestsALowerVariantsSegmentTheCopyReaches() {
    transcodeExecutor.limitJobSlots(1);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    publishFirstSegmentFromTheRunningAttempt(session);
    producerLifecycle.completeVariantSwitch(
        producerLifecycle.prepareRequestedVariant(
            registration, StreamSession.defaultVariant(), "segment0.m4s"));
    createEncodeSession();

    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment4.m4s");

    assertThat(transcodeExecutor.isRunning(registration, "720p")).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, StreamSession.defaultVariant())).isTrue();
  }

  // ADR 0089: the variant that the player leaves runs until the switch delivers, also beside a
  // copy.
  @ParameterizedTest(name = "from {0} to {1}")
  @CsvSource({"default, 720p", "720p, default"})
  @DisplayName(
      "Should stop the variant that the player left when it receives the first segment after a"
          + " switch between a copy and its lower variant")
  void shouldStopTheLeftVariantWhenASwitchBetweenACopyAndItsLowerVariantDelivers(
      String left, String next) {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    producerLifecycle.completeVariantSwitch(
        producerLifecycle.prepareRequestedVariant(registration, left, segmentOf(left, 0)));
    var switching =
        producerLifecycle.prepareRequestedVariant(registration, next, segmentOf(next, 1));
    var runningDuringTheSwitch =
        Stream.of(left, next)
            .filter(label -> transcodeExecutor.isRunning(registration, label))
            .toList();

    producerLifecycle.completeVariantSwitch(switching);

    assertThat(runningDuringTheSwitch).containsExactly(left, next);
    assertThat(transcodeExecutor.isRunning(registration, left)).isFalse();
    assertThat(transcodeExecutor.isRunning(registration, next)).isTrue();
  }

  private static String segmentOf(String variantLabel, int sequenceNumber) {
    var name = "segment" + sequenceNumber + ".m4s";
    return variantLabel.equals(StreamSession.defaultVariant()) ? name : variantLabel + "/" + name;
  }

  @Test
  @DisplayName("Should use single variant when explicit quality is specified")
  void shouldUseSingleVariantWhenExplicitQualityIsSpecified() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());

    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height, QualityVariant::label)
        .containsExactly(tuple(1280, 720, StreamSession.defaultVariant()));
    assertThat(session.getHandle()).isPresent();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fixedQualitiesAndTheirEncodedPictures")
  @DisplayName(
      "Should encode a fixed quality within its picture box when the source is larger, never"
          + " enlarging it")
  void shouldEncodeAFixedQualityWithinItsPictureBoxWhenTheSourceIsLargerNeverEnlargingIt(
      FixedQualityPicture fixedQuality) {
    var source = fixedQuality.source();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(source.width())
            .height(source.height())
            .build());
    var options = StreamingOptions.builder().quality(fixedQuality.quality()).build();

    createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request ->
            assertThat(new PictureSize(request.width(), request.height()))
                .isEqualTo(fixedQuality.picture()));
  }

  static Stream<FixedQualityPicture> fixedQualitiesAndTheirEncodedPictures() {
    var uhd = new PictureSize(3840, 2160);
    var fullHd = new PictureSize(1920, 1080);
    return Stream.of(
        FixedQualityPicture.builder()
            .source(uhd)
            .quality(VideoQuality.FULL_HD_1080P)
            .picture(fullHd)
            .build(),
        FixedQualityPicture.builder().source(uhd).quality(VideoQuality.UHD_4K).picture(uhd).build(),
        FixedQualityPicture.builder()
            .source(fullHd)
            .quality(VideoQuality.UHD_4K)
            .picture(fullHd)
            .build(),
        FixedQualityPicture.builder()
            .source(uhd)
            .quality(VideoQuality.LOW_360P)
            .picture(new PictureSize(640, 360))
            .build());
  }

  @Builder
  record FixedQualityPicture(PictureSize source, VideoQuality quality, PictureSize picture) {}

  @Test
  @DisplayName(
      "Should encode a fixed quality within the viewer's maximum height when the source is taller")
  void shouldEncodeAFixedQualityWithinTheViewersMaximumHeightWhenTheSourceIsTaller() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var options =
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).maxHeight(300).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(534);
          assertThat(request.height()).isEqualTo(300);
        });
    assertThat(playlist).contains(",RESOLUTION=534x300,");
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

  @Test
  @DisplayName(
      "Should offer every variant of the ladder when fewer job slots are free than the ladder has"
          + " variants")
  void shouldOfferEveryVariantOfTheLadderWhenFewerJobSlotsAreFreeThanTheLadderHasVariants() {
    transcodeExecutor.setAvailableSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(transcodeExecutor.getStartedVariants()).containsExactly("480p");
  }

  // ADR 0100: a codec family whose hardware encoder failed earlier in the playback session encodes
  // on its software encoder, so the encode plans only what that encoder writes.
  @Test
  @DisplayName(
      "Should encode 8-bit SDR on the software encoder when the codec family's hardware encoder"
          + " failed earlier in the playback session and only that hardware encoder writes 10 bits")
  void shouldEncode8BitSdrOnTheSoftwareEncoderWhenOnlyTheFailedHardwareEncoderWrites10Bits() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(
        AV1_WORKER,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(av1Nvenc().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT))
                .build()));
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    probeResults.setDefaultProbe(
        hevcMain10Probe(
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.SDR)))
                    .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                    .build()));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(session.getTranscodeDecision().softwareEncoder()).isTrue();
    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::encoder)
        .containsOnly(libsvtav1());
    assertThat(transcodeExecutor.getStartedRequests())
        .first()
        .extracting(TranscodeRequest::pinnedEncoder)
        .isEqualTo(Optional.of(libsvtav1()));
  }

  // A worker runs a software encode only on a software encoder of its codec family (ADR 0044). The
  // failed hardware encoder, offered or withdrawn, tells nothing about what that software encoder
  // writes, so the stream session waits for one in every range the client plays (ADR 0100).
  @ParameterizedTest(name = "{0}")
  @MethodSource("clientsOfAHeldAv1FamilyWithoutASoftwareEncoder")
  @DisplayName(
      "Should refuse for lack of capacity when the codec family's hardware encoder failed earlier"
          + " in the playback session and no worker has a software encoder of the family")
  void shouldRefuseForLackOfCapacityWhenNoWorkerHasASoftwareEncoderOfTheFamilyWhoseHardwareFailed(
      List<WorkerVerifiedEncoder> av1Encoders, CompatibleBase clientBase) {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, av1Encoders);

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(clientBase)))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // The client played the encode that the continuation continues. A worker stops offering a
  // hardware encoder that failed (ADR 0100), and it may do so before it reports the failure.
  @ParameterizedTest(name = "{0}")
  @MethodSource("av1EncodersOfAWorkerWithoutASoftwareAv1Encoder")
  @DisplayName(
      "Should refuse a software continuation for lack of capacity when no worker has a software"
          + " encoder of its codec family")
  void shouldRefuseASoftwareContinuationForLackOfCapacityWhenNoWorkerHasASoftwareEncoderOfItsFamily(
      List<WorkerVerifiedEncoder> av1Encoders) {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, av1Encoders);

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.SDR)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareContinuation(
                    Optional.of(new SoftwareContinuation("av1", EncodeFormat.SDR_8_BIT)))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  static Stream<Arguments> clientsOfAHeldAv1FamilyWithoutASoftwareEncoder() {
    return Stream.of(CompatibleBase.SDR, CompatibleBase.PQ)
        .flatMap(base ->
            failedAv1EncoderOfferedOrWithdrawn()
                .map(encoders ->
                    Arguments.of(
                        Named.of(
                            "a client of AV1 in " + base + ", and " + encoders.getName(),
                            encoders.getPayload()),
                        base)));
  }

  static Stream<Arguments> av1EncodersOfAWorkerWithoutASoftwareAv1Encoder() {
    return failedAv1EncoderOfferedOrWithdrawn().map(Arguments::of);
  }

  private static Stream<Named<List<WorkerVerifiedEncoder>>> failedAv1EncoderOfferedOrWithdrawn() {
    return Stream.of(
        Named.of("the worker still offers the failed hardware encoder", List.of(av1Nvenc())),
        Named.of("the worker withdrew the failed hardware encoder", List.of()));
  }

  // A lack of capacity never turns into a copy over the viewer's limits, and a held codec family
  // that waits for a software encoder lacks capacity (ADR 0100).
  @Test
  @DisplayName(
      "Should refuse for lack of capacity rather than copy over the viewer's limits when the only"
          + " codec family that the client takes in an encode waits for a software encoder")
  void
      shouldRefuseForLackOfCapacityRatherThanCopyOverTheViewersLimitsWhenTheEncodeWaitsForASoftwareEncoder() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of());
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(declarationBuilderFor(HEVC, AV1).build())
                .options(OVER_THE_MAXIMUM_BITRATE)
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // The history's failed formats still bind a codec family that waits for a software encoder, so a
  // client that plays it only in a failed range has nothing to wait for.
  @Test
  @DisplayName(
      "Should refuse for no eligible video format when no worker has a software encoder of the held"
          + " codec family and the only range the client plays failed earlier")
  void shouldRefuseForNoEligibleVideoFormatWhenTheOnlyRangeTheClientPlaysFailedEarlier() {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.PQ)))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .excludedEncodeFormats(Set.of(EncodeFormat.hdr(VideoRange.PQ)))
                .build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isZero();
  }

  // The worker's hardware AV1 encoder lists no encode feature, and the worker has no software AV1
  // encoder. The source is HDR10 HEVC.
  private void useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(av1Nvenc()));
    probeResults.setDefaultProbe(hdr10HevcProbe());
  }

  @Test
  @DisplayName("Should reject ABR session when every worker job slot is taken")
  void shouldRejectAbrSessionWhenEveryWorkerJobSlotIsTaken() {
    transcodeExecutor.limitJobSlots(3);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());

    var singleVariantOptions =
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    for (int i = 0; i < 3; i++) {
      var file = seedMediaFile();
      createSession(file.getId(), UUID.randomUUID(), singleVariantOptions);
    }

    var abrOptions = defaultOptions();
    var abrFile = seedMediaFile();
    var abrFileId = abrFile.getId();
    var profileId = UUID.randomUUID();

    assertThat(service.createSession(createStreamSessionCommand(abrFileId, profileId, abrOptions)))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
  }

  // The first decision found a free encoder and no room for its job attempt, so the refusal names
  // the missing room and not a busy encoder.
  @Test
  @DisplayName(
      "Should count a lack of room when the last free encoder is taken before the server decides the"
          + " stream session again")
  void shouldCountALackOfRoomWhenTheLastFreeEncoderIsTakenBeforeTheSecondDecision() {
    var executor =
        new FakeTranscodeExecutor() {
          @Override
          public int availableSlots(VariantRequirements requirements) {
            setEncodeSlots(Map.of("h264", 0));
            return super.availableSlots(requirements);
          }
        };
    executor.limitJobSlots(0);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var outcome =
        serviceWith(executor, runtimeRegistry)
            .createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
  }

  // The probe does not report keyframes, so the server refuses the copy. The encode in its place
  // has a free encoder but no room, so the server decides twice and counts the refusal twice.
  @Test
  @DisplayName(
      "Should count two copy refusals when the worker with a free encoder has no room for the encode"
          + " that replaces the copy")
  void shouldCountTwoCopyRefusalsWhenTheWorkerWithAFreeEncoderHasNoRoomForTheEncode() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    transcodeExecutor.limitJobSlots(0);
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).contains("h264");

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(meters.get("streamarr.streaming.stream_copy_refusals").counter().count())
        .isEqualTo(2.0);
  }

  @Test
  @DisplayName(
      "Should refuse a stream session for lack of capacity when another start takes the last worker job slot after its admission")
  void
      shouldRefuseAStreamSessionForLackOfCapacityWhenAnotherStartTakesTheLastWorkerJobSlotAfterItsAdmission() {
    var startOnNextRegistration = new AtomicReference<Runnable>();
    runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            var registered = super.register(session);
            Optional.ofNullable(startOnNextRegistration.getAndSet(null)).ifPresent(Runnable::run);
            return registered;
          }
        };
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    transcodeExecutor.limitJobSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var interloper =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var refused =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var interloperOutcome =
        new AtomicReference<Outcome<StreamSession, CreateStreamSessionRejection>>();
    startOnNextRegistration.set(
        () -> interloperOutcome.set(createSessionOnAnotherThread(interloper)));

    var outcome = service.createSession(refused);

    assertThat(interloperOutcome.get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(runtimeRegistry.findById(refused.registration().streamSessionId())).isEmpty();
    assertThat(transcodeExecutor.getRunningCount()).isOne();
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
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

  // For a test that runs it during a registration, which holds another stream session's mutex.
  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionOnAnotherThread(
      CreateStreamSessionCommand command) {
    try (var start = BoundedTask.start(() -> service.createSession(command))) {
      return start.await(Duration.ofSeconds(5));
    } catch (Exception failure) {
      throw new AssertionError("The other stream session's start failed", failure);
    }
  }

  // The player plays 480p, then asks for 1080p. The session keeps 480p as its left variant while
  // that request finds no segment. The switch finishes after the test.
  private HeldSwitch switchTo1080p(StreamSession session) {
    upload(session, "480p", "480p/segment0.m4s");
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var switching = new HeldSwitch(session);
    heldSwitches.add(switching);
    switching.awaitTheMiss();
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
    return switching;
  }

  // Holds the request for 1080p right after it finds no segment. It holds no session mutex there,
  // so a stop can always take that mutex.
  private final class HeldSwitch {

    private final StreamSession session;
    private final CountDownLatch missed = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CompletableFuture<SegmentDelivery> delivery;

    private HeldSwitch(StreamSession session) {
      this.session = session;
      segmentStore.afterNextMiss(this::hold);
      delivery =
          CompletableFuture.supplyAsync(
              () -> coordinator.deliver(session.getRegistration(), "1080p", "1080p/segment1.m4s"),
              Thread::startVirtualThread);
    }

    private void hold() {
      missed.countDown();
      awaitWithinBound(release);
    }

    private void awaitTheMiss() {
      awaitWithinBound(missed);
    }

    private List<String> runningVariants() {
      return Stream.of("480p", "1080p")
          .filter(label -> transcodeExecutor.isRunning(session.getRegistration(), label))
          .toList();
    }

    private void finish() {
      try {
        upload(session, "1080p", "1080p/segment1.m4s");
      } finally {
        release.countDown();
      }

      assertThat(delivery)
          .succeedsWithin(Duration.ofSeconds(5))
          .isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while a segment request was held", e);
    }
  }

  // Stores the segment, then wakes the requests held on its variant, as a worker's upload does.
  private void upload(StreamSession session, String variantLabel, String segmentName) {
    segmentStore.addSegment(session.getRegistration(), segmentName, new byte[] {1});
    transcodeExecutor.heldSegmentRequests().wakeVariant(session.getRegistration(), variantLabel);
  }

  // Stores the default variant's first segment and credits it to the running job attempt.
  private void publishFirstSegmentFromTheRunningAttempt(StreamSession session) {
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    jobAttemptPauser.mediaSegmentPublished(
        MediaSegmentPublishedEvent.builder()
            .registration(session.getRegistration())
            .jobAttemptId(session.getHandle().orElseThrow().attemptId())
            .variantLabel(StreamSession.defaultVariant())
            .segmentIndex(0)
            .executionTarget(ExecutionTargetId.LOCAL)
            .build());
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
