package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.ServerSettingsFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantWithoutAWorkerEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.ServerUploadBudget;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Getter;
import lombok.Setter;

/**
 * One server whose Auto copies list encoded lower variants, through the real transcode decision,
 * ladder, segment delivery and playlist. Its worker, media files and probes are fakes.
 */
final class LowerVariantPlayback {

  static final int DOLBY_VISION_LEVEL = 6;
  static final Set<VideoEncodeFeature> EVERY_ENCODE_FEATURE = Set.of(VideoEncodeFeature.values());
  static final List<CompatibleBase> EVERY_RANGE =
      List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG);
  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Set<String> ENCODED_CODEC_FAMILIES = Set.of("h264", "hevc", "av1");

  @Getter private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();

  @Getter
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();

  @Getter private final StreamingRig rig;
  @Getter private final PlaybackSessionService playback;
  @Getter private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  @Getter private final FakeSegmentStore segments = new FakeSegmentStore();

  @Getter
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  @Getter
  private final ServerSettingsService settings = ServerSettingsFixture.defaultServerSettings();

  @Setter private StreamUrlLimit streamUrlLimit = _ -> true;
  private final ServerUploadBudget uploadBudget;
  private final SubtitleTrackSwitcher subtitles;

  LowerVariantPlayback() {
    this(Runnable::run);
  }

  // Each later format attempt starts on the executor.
  LowerVariantPlayback(Executor formatAttempts) {
    letTheWorkerEncode(ENCODED_CODEC_FAMILIES);
    workers.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.values()))
                .dolbyVisionSampleEntries(Set.of(VideoSampleEntry.DVH1))
                .build()));
    rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .runtimeRegistry(streamSessions)
            .heldRequests(workers.heldSegmentRequests())
            .eventPublisher(this::dispatchToPlayback)
            .build();
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(settings)
            .runtimeRegistry(streamSessions)
            .producerLifecycle(rig.lifecycle())
            .otherInstances(Map::of)
            .properties(PROPERTIES)
            .meterRegistry(meters)
            .build();
    playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streaming())
            .authorityGate(new FakePlaybackAuthorityGate())
            .executor(formatAttempts)
            .maximumFormatAttempts(4)
            .build();
    subtitles =
        new SubtitleTrackSwitcher(
            playback,
            new ReplacementSubtitleTracks((_, _) -> StreamSessionSubtitles.none(), mediaFiles));
  }

  private StreamSessionService streaming() {
    return streamSessionServiceBuilder()
        .serverSettings(settings)
        .uploadBudget(uploadBudget)
        .streamUrlLimit(session -> streamUrlLimit.admits(session))
        .mediaFileRepository(mediaFiles)
        .connectedWorkers(workers)
        .segmentStore(segments)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(streamSessions)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .build();
  }

  // Hands the failure events of segment delivery to the playback session service on the publishing
  // thread, as Spring does.
  private void dispatchToPlayback(Object event) {
    switch (event) {
      case RequestedVariantHardwareEncoderFailedEvent failed ->
          playback.onRequestedVariantHardwareEncoderFailed(failed);
      case VariantRecoveryExhaustedEvent exhausted ->
          playback.onVariantRecoveryExhausted(exhausted);
      case RequestedVariantWithoutAWorkerEvent missing ->
          playback.onRequestedVariantWithoutAWorker(missing);
      default -> {
        // The playback session service listens to no other event that the rig publishes.
      }
    }
  }

  // Without this, the worker also encodes 8-bit SDR in each codec family that the encoders lack.
  void letTheWorkerEncodeOnlyWith(WorkerVerifiedEncoder... encoders) {
    letTheWorkerEncode(
        Stream.of(encoders)
            .map(encoder -> encoder.backend().codecFamily())
            .collect(Collectors.toSet()));
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(encoders));
  }

  private void letTheWorkerEncode(Set<String> codecFamilies) {
    workers.setEncodableVideoCodecFamilies(codecFamilies);
    workers.setVerifiedVideoCodecFamiliesByWorker(
        List.of(
            WorkerVerifiedCodecFamilies.builder()
                .workerId(UUID.randomUUID())
                .codecFamilies(codecFamilies)
                .build()));
  }

  void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    accepted(
        settings.changeUploadBudget(
            AuthenticatedIdentityFixture.accountScopedBuilder().build(),
            Optional.of(megabitsPerSecond)));
  }

  StartPlaybackSessionCommand startAuto(ClientCapabilityDeclaration client) {
    var file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/hdr.mkv")
                .filename("hdr.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    return StartPlaybackSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(file.getId())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .capabilityDeclaration(client)
        .networkRoute(NetworkRoute.INTERNET)
        .build();
  }

  // A worker whose H.265 and H.264 encoders write every range, and an HDR10 source that Auto
  // copies above 720p, 480p and 360p in 10-bit PQ H.265.
  PlaybackSessionSnapshot startAnHdr10CopyBesideLowerVariants(StartPlaybackSessionCommand command) {
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL, List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264")));
    probes.setDefaultProbe(hevc(CompatibleBase.PQ));
    var copy = accepted(playback.start(command));
    assertThat(sessionOf(copy).getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
    return copy;
  }

  // An H.264 source that Auto copies above 720p, 480p and 360p, and a first playback whose copy
  // leaves room under an 11 Mb/s upload budget for the next playback's lower variants but not for
  // its copy.
  PlaybackSessionSnapshot startAPlaybackThatLeavesNoRoomForTheNextCopy() {
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(encoder("h264", "libx264")));
    probes.setDefaultProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build());
    var first = accepted(playback.start(startAuto(clientThatPlaysEveryRange())));
    setInternetUploadMegabitsPerSecond(11);
    return first;
  }

  // While the request for 360p finds no segment, the stream session keeps 480p as its left variant.
  void switchFrom480pTo360p(StreamSessionRegistration viewer, Runnable whileBothRun) {
    rig.lifecycle().prepareRequestedVariant(viewer, "480p", "480p/segment0.m4s");
    segments.addSegment(viewer, "480p/segment0.m4s", new byte[] {1});
    assertThatASegmentIsIn(rig.coordinator().deliver(viewer, "480p", "480p/segment0.m4s"));
    segments.afterNextMiss(() -> {
      whileBothRun.run();
      segments.addSegment(viewer, "360p/segment1.m4s", new byte[] {1});
      workers.heldSegmentRequests().wakeVariant(viewer, "360p");
    });
    assertThatASegmentIsIn(rig.coordinator().deliver(viewer, "360p", "360p/segment1.m4s"));
  }

  static void assertThatASegmentIsIn(SegmentDelivery delivery) {
    assertThat(delivery)
        .isInstanceOfSatisfying(
            SegmentDelivery.Ready.class,
            ready -> {
              try (var segment = ready.segment()) {
                assertThat(segment.length()).isPositive();
              }
            });
  }

  List<String> streamInfEntries(PlaybackSessionSnapshot snapshot) {
    return multivariantPlaylist(snapshot)
        .filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))
        .toList();
  }

  List<String> listedPlaylists(PlaybackSessionSnapshot snapshot) {
    return multivariantPlaylist(snapshot)
        .filter(line -> !line.startsWith("#"))
        .map(uri -> uri.substring(0, uri.indexOf('?')))
        .toList();
  }

  private Stream<String> multivariantPlaylist(PlaybackSessionSnapshot snapshot) {
    return new HlsPlaylistService(PROPERTIES, uploadBudget)
        .generateMultivariantPlaylist(sessionOf(snapshot), "t")
        .lines();
  }

  List<String> runningVariants(StreamSessionRegistration registration) {
    return Stream.of(StreamSession.defaultVariant(), "720p", "480p", "360p")
        .filter(label -> workers.isRunning(registration, label))
        .toList();
  }

  // Each later job attempt of the variant ends right after its start, before it stores a segment.
  // The list names the worker of each such job attempt.
  List<ExecutionTargetId> loseEachJobAttemptOf(String variantLabel) {
    var lostOn = new CopyOnWriteArrayList<ExecutionTargetId>();
    workers.afterEachStart(started -> {
      var registration = started.registration();
      if (started.variantLabel().equals(variantLabel)) {
        lostOn.add(workers.runningExecutionTarget(registration, variantLabel).orElseThrow());
        workers.markDead(registration.streamSessionId(), variantLabel);
      }
    });
    return lostOn;
  }

  PlaybackSessionSnapshot rejectCurrentFormatAttempt(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return playback
        .reportFormatFailure(
            ReportPlaybackFormatFailureCommand.builder()
                .playbackSessionId(snapshot.playbackSessionId())
                .streamSessionId(snapshot.currentFormatAttempt().streamSessionId())
                .identity(command.identity())
                .reason(PlaybackFormatFailure.DECODE_ERROR)
                .build())
        .orElseThrow();
  }

  PlaybackSessionSnapshot switchSubtitle(
      PlaybackSessionSnapshot playing, StartPlaybackSessionCommand command, OptionalInt position) {
    return accepted(trySwitchingSubtitle(playing, command, position));
  }

  Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> trySwitchingSubtitle(
      PlaybackSessionSnapshot playing, StartPlaybackSessionCommand command, OptionalInt position) {
    return subtitles.switchSubtitleTrack(
        SwitchPlaybackSubtitleTrackCommand.builder()
            .playbackSessionId(playing.playbackSessionId())
            .streamSessionId(playing.currentFormatAttempt().streamSessionId())
            .identity(command.identity())
            .position(Duration.ofSeconds(90))
            .subtitleTrackPosition(position)
            .build());
  }

  PlaybackSessionSnapshot snapshotOf(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return playback.access(playbackRequest(snapshot, command)).orElseThrow();
  }

  static StreamSession sessionOf(PlaybackSessionSnapshot snapshot) {
    if (snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)) {
      return session;
    }

    throw new AssertionError("Expected a ready format attempt: " + snapshot.currentFormatAttempt());
  }

  static TerminalTranscodeFailureEvent terminalFailure(
      StreamSessionRegistration registration, String variantLabel, TranscodeFailure failure) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(variantLabel)
        .failure(failure)
        .build();
  }

  // An HEVC entry that declares every range, HDR10+ and Dolby Vision profiles 5, 8.1 and 8.4, and
  // an AV1 entry that declares every range at 10 bits, beside H.264 SDR and stereo AAC.
  static ClientCapabilityDeclaration clientThatPlaysEveryRange() {
    return clientWith(
        hevcEntryBuilder()
            .compatibleBases(EVERY_RANGE)
            .hdr10Plus(true)
            .dolbyVisionProfiles(
                profiles(
                    DolbyVisionProfile.PROFILE_5,
                    DolbyVisionProfile.PROFILE_8_1,
                    DolbyVisionProfile.PROFILE_8_4))
            .build(),
        av1EntryBuilder().compatibleBases(EVERY_RANGE).build());
  }

  // The entries beside H.264 SDR and stereo AAC.
  static ClientCapabilityDeclaration clientWith(VideoCapabilityEntry... entries) {
    return defaultDeclarationBuilder()
        .video(
            Stream.concat(Arrays.stream(entries), Stream.of(h264EntryBuilder().build()))
                .distinct()
                .toList())
        .build();
  }

  private static List<DolbyVisionProfileCapability> profiles(DolbyVisionProfile... profiles) {
    return Stream.of(profiles)
        .map(
            profile -> DolbyVisionProfileCapability.builder().profile(profile).maxLevel(13).build())
        .toList();
  }

  static WorkerVerifiedEncoder x265(Set<VideoEncodeFeature> features) {
    return encoder("hevc", "libx265", features);
  }

  // A software encoder that lists no encode feature, so it writes 8-bit SDR alone.
  static WorkerVerifiedEncoder encoder(String codecFamily, String encoder) {
    return encoder(codecFamily, encoder, Set.of());
  }

  static WorkerVerifiedEncoder encoder(
      String codecFamily, String encoder, Set<VideoEncodeFeature> features) {
    return verified(
        EncoderBackend.builder()
            .codecFamily(codecFamily)
            .encoder(encoder)
            .kind(EncoderBackend.Kind.SOFTWARE),
        features);
  }

  // The codec preference puts a hardware AV1 encoder first (ADR 0009).
  static WorkerVerifiedEncoder av1Nvenc() {
    return hardwareEncoder("av1", "av1_nvenc");
  }

  static WorkerVerifiedEncoder av1Nvenc(Set<VideoEncodeFeature> features) {
    return hardwareEncoder("av1", "av1_nvenc", features);
  }

  static WorkerVerifiedEncoder hevcNvenc() {
    return hardwareEncoder("hevc", "hevc_nvenc");
  }

  static WorkerVerifiedEncoder h264Nvenc() {
    return hardwareEncoder("h264", "h264_nvenc");
  }

  // A hardware encoder that lists every encode feature.
  private static WorkerVerifiedEncoder hardwareEncoder(String codecFamily, String encoder) {
    return hardwareEncoder(codecFamily, encoder, EVERY_ENCODE_FEATURE);
  }

  private static WorkerVerifiedEncoder hardwareEncoder(
      String codecFamily, String encoder, Set<VideoEncodeFeature> features) {
    return verified(
        EncoderBackend.builder()
            .codecFamily(codecFamily)
            .encoder(encoder)
            .kind(EncoderBackend.Kind.HARDWARE),
        features);
  }

  private static WorkerVerifiedEncoder verified(
      EncoderBackend.EncoderBackendBuilder backend, Set<VideoEncodeFeature> features) {
    return WorkerVerifiedEncoder.builder()
        .backend(backend.build())
        .keyframeVerified(true)
        .encodeFeatures(features)
        .build();
  }

  // The default source in the compatible base, with neither HDR10+ nor Dolby Vision.
  static MediaProbe hevc(CompatibleBase base) {
    return hevcSource(VideoPlaybackFactsFixture.rangeWithoutEnhancement(base));
  }

  static MediaProbe hevcSource(VideoDynamicRange range) {
    return hevcSourceWith(hevcFacts().dynamicRange(range).build());
  }

  // A single-layer source with the profile's record at level 6 on the profile's base.
  static MediaProbe dolbyVisionSource(DolbyVisionProfile profile) {
    var compatibilityId =
        switch (profile.compatibleBase()) {
          case HLG -> 4;
          case NONE -> 0;
          default -> 1;
        };
    return hevcSource(
        new VideoDynamicRange(
            profile.compatibleBase(),
            Presence.ABSENT,
            new DolbyVision.Present(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(profile.profileNumber()))
                        .level(OptionalInt.of(DOLBY_VISION_LEVEL))
                        .baseLayerCompatibilityId(OptionalInt.of(compatibilityId))
                        .baseLayer(true)
                        .rpu(true)
                        .build()),
                Presence.PRESENT)));
  }

  // 10-bit HEVC Main 10 at 24 fps.
  static VideoPlaybackFacts.VideoPlaybackFactsBuilder hevcFacts() {
    return VideoPlaybackFactsFixture.sdrH264FactsBuilder()
        .streamIndex(0)
        .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
        .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
        .bitDepth(OptionalInt.of(10))
        .codecString(Optional.of("hvc1.2.4.L150.90"))
        .videoProperties(
            Optional.of(
                VideoStreamProperties.builder()
                    .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
                    .codecLevel(OptionalInt.of(40))
                    .codecTier(Optional.of(VideoCodecTier.MAIN))
                    .firstFramesRead(true)
                    .build()));
  }

  // The source with a PGS track after its other streams.
  static MediaProbe withAnImageTrack(MediaProbe source) {
    var videoAndAudio = ProbeFixture.completeProbe(source).streams();
    var imageTrack = subtitleTrack("hdmv_pgs_subtitle").index(videoAndAudio.size()).build();
    return source.toBuilder()
        .streams(Stream.concat(videoAndAudio.stream(), Stream.of(imageTrack)).toList())
        .build();
  }

  // The default 1080p source, whose keyframes open every 6 s interval, beside stereo AAC.
  static MediaProbe hevcSourceWith(VideoPlaybackFacts facts) {
    return defaultProbeBuilder()
        .audioChannels(OptionalInt.of(2))
        .containerFormat(Optional.of("matroska,webm"))
        .videoCodec("hevc")
        .videoPlaybackFacts(Optional.of(facts))
        .build();
  }

  // AV1 Main at 24 fps in the compatible base, with neither HDR10+ nor Dolby Vision.
  static MediaProbe av1Source(CompatibleBase base, int bitDepth) {
    return defaultProbeBuilder()
        .audioChannels(OptionalInt.of(2))
        .containerFormat(Optional.of("matroska,webm"))
        .videoCodec("av1")
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .codecFamily(Optional.of(ProbedCodecFamily.AV1))
                    .bitDepth(OptionalInt.of(bitDepth))
                    .codecString(Optional.of("av01.0.08M.%02d".formatted(bitDepth)))
                    .dynamicRange(VideoPlaybackFactsFixture.rangeWithoutEnhancement(base))
                    .videoProperties(
                        Optional.of(
                            VideoStreamProperties.builder()
                                .codecProfile(Optional.of(VideoCodecProfile.AV1_MAIN))
                                .codecLevel(OptionalInt.of(40))
                                .codecTier(Optional.of(VideoCodecTier.MAIN))
                                .firstFramesRead(true)
                                .build()))
                    .build()))
        .build();
  }
}
