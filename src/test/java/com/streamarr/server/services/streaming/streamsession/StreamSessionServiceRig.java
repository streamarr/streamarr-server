package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeLearnedStreamEndRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session service over fakes with 6 s segments. A media file has the default probe at
 * 23.976 fps until a test stores another. {@code toBuilder} builds a second service, which shares
 * everything that the builder takes. The rest is new.
 */
final class StreamSessionServiceRig {

  private final PlaybackLanguagePreferences languagePreferences;
  private final FakeMediaFileRepository mediaFiles;
  private final FakeMediaFileContainerInfoRepository probeResults;
  private final FakeLearnedStreamEndRepository learnedStreamEnds;
  private final FakeTranscodeExecutor transcodeExecutor;
  private final FakeSegmentStore segmentStore;
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<StreamSessionRegistration> sessionMutex;
  private final FakePlaybackAuthorityGate authorityGate;
  private final ServerSettingsService serverSettings;
  private final SimpleMeterRegistry meters;
  private final SegmentDeliveryCoordinator coordinator;
  private final ProducerLifecycleService producerLifecycle;
  private final MediaSegmentPublicationListener mediaSegmentPublications;
  private final ServerUploadBudget uploadBudget;
  private final StreamSessionService service;

  @Builder(toBuilder = true)
  private StreamSessionServiceRig(
      @NonNull PlaybackLanguagePreferences languagePreferences,
      @NonNull FakeMediaFileRepository mediaFiles,
      @NonNull FakeMediaFileContainerInfoRepository probeResults,
      @NonNull FakeTranscodeExecutor transcodeExecutor,
      @NonNull FakeSegmentStore segmentStore,
      @NonNull FakeRuntimeStreamSessionRegistry runtimeRegistry,
      @NonNull MutexFactory<StreamSessionRegistration> sessionMutex,
      @NonNull FakePlaybackAuthorityGate authorityGate,
      @NonNull ServerSettingsService serverSettings,
      @NonNull SimpleMeterRegistry meters,
      FakeLearnedStreamEndRepository learnedStreamEnds) {
    this.languagePreferences = languagePreferences;
    this.mediaFiles = mediaFiles;
    this.probeResults = probeResults;
    this.transcodeExecutor = transcodeExecutor;
    this.segmentStore = segmentStore;
    this.runtimeRegistry = runtimeRegistry;
    this.sessionMutex = sessionMutex;
    this.authorityGate = authorityGate;
    this.serverSettings = serverSettings;
    this.meters = meters;
    this.learnedStreamEnds =
        Optional.ofNullable(learnedStreamEnds)
            .orElseGet(() -> new FakeLearnedStreamEndRepository(probeResults));
    var properties = streamingProperties();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .sessionMutex(sessionMutex)
            .build();
    coordinator = rig.coordinator();
    producerLifecycle = rig.lifecycle();
    mediaSegmentPublications = rig.mediaSegmentPublications();
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(serverSettings)
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .otherInstances(Map::of)
            .properties(properties)
            .meterRegistry(meters)
            .build();
    service =
        streamSessionServiceBuilder()
            .uploadBudget(uploadBudget)
            .serverSettings(serverSettings)
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(
                playbackProbeServiceBuilder(probeResults)
                    .learnedStreamEnds(this.learnedStreamEnds)
                    .build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(authorityGate)
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .sessionMedia(
                new SessionMediaChooser(
                    languagePreferences, (_, _) -> StreamSessionSubtitles.none()))
            .build();
  }

  static StreamingProperties streamingProperties() {
    return StreamingProperties.builder()
        .targetSegmentDuration(Duration.ofSeconds(6))
        .sessionTimeout(Duration.ofSeconds(60))
        .build();
  }

  StreamSessionService service() {
    return service;
  }

  FakeMediaFileRepository mediaFiles() {
    return mediaFiles;
  }

  FakeMediaFileContainerInfoRepository probeResults() {
    return probeResults;
  }

  FakeLearnedStreamEndRepository learnedStreamEnds() {
    return learnedStreamEnds;
  }

  FakeTranscodeExecutor transcodeExecutor() {
    return transcodeExecutor;
  }

  FakeSegmentStore segmentStore() {
    return segmentStore;
  }

  FakeRuntimeStreamSessionRegistry runtimeRegistry() {
    return runtimeRegistry;
  }

  FakePlaybackAuthorityGate authorityGate() {
    return authorityGate;
  }

  ServerSettingsService serverSettings() {
    return serverSettings;
  }

  SimpleMeterRegistry meters() {
    return meters;
  }

  SegmentDeliveryCoordinator coordinator() {
    return coordinator;
  }

  ProducerLifecycleService producerLifecycle() {
    return producerLifecycle;
  }

  MediaSegmentPublicationListener mediaSegmentPublications() {
    return mediaSegmentPublications;
  }

  ServerUploadBudget uploadBudget() {
    return uploadBudget;
  }

  double capacityRefusals(String cause) {
    var counter =
        meters.find("streamarr.streaming.capacity_refusals").tag("cause", cause).counter();
    if (counter == null) {
      return 0;
    }

    return counter.count();
  }

  /** Saves a matched media file that belongs to no title. */
  MediaFile seedMediaFile() {
    return mediaFiles.save(
        MediaFile.builder()
            .filepathUri("file:///media/movies/test.mkv")
            .filename("test.mkv")
            .status(MediaFileStatus.MATCHED)
            .size(1_000_000L)
            .build());
  }

  StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return accepted(
        service.createSession(createStreamSessionCommand(mediaFileId, profileId, options)));
  }

  StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(mediaFileId, UUID.randomUUID())
                .capabilityDeclaration(declaration)
                .build()));
  }

  /** A command for a media file and a Profile of its own. */
  CreateStreamSessionCommand createCommandDeclaring(ClientCapabilityDeclaration declaration) {
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .capabilityDeclaration(declaration)
        .build();
  }

  /** The stream session, when the server grants the request of the Profile that started it. */
  Optional<StreamSession> accessSession(StreamSession session) {
    return service.accessSession(playbackRequest(session)).granted();
  }

  Outcome<StreamSession, CreateStreamSessionRejection> createSessionDeclaring(
      ClientCapabilityDeclaration declaration, StreamingOptions options) {
    return service.createSession(
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(options)
            .capabilityDeclaration(declaration)
            .build());
  }

  CreateStreamSessionCommand localNetworkEncode() {
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .options(StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build())
        .networkRoute(NetworkRoute.LOCAL_NETWORK)
        .build();
  }

  /**
   * A stream session with a DTS source. The declaration lists stereo AAC and 7.1 E-AC-3 but no DTS,
   * so the server encodes the audio.
   */
  StreamSession createDtsSession(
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

  /**
   * Starts a stream session on another thread and waits for its outcome. A test can do so during a
   * registration, which holds the mutex of another stream session.
   */
  Outcome<StreamSession, CreateStreamSessionRejection> createSessionOnAnotherThread(
      CreateStreamSessionCommand command) {
    try (var start = BoundedTask.start(() -> service.createSession(command))) {
      return start.await(Duration.ofSeconds(5));
    } catch (Exception failure) {
      throw new AssertionError("The other stream session's start failed", failure);
    }
  }

  /**
   * A 1080p HEVC source that the H.264 client cannot play. Its Auto playlist lists 480p first
   * (1.628 Mb/s with audio), then 1080p (5.128), 720p (3.128) and 360p (0.928), as ADR 0008 says.
   */
  static MediaProbe encodedSourceProbe() {
    return defaultProbeBuilder().videoCodec("hevc").build();
  }

  /** An Auto encode of {@link #encodedSourceProbe}, which stays the default probe. */
  StreamSession createEncodeSession() {
    probeResults.setDefaultProbe(encodedSourceProbe());
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  /**
   * Starts a copy that counts at its 5 Mb/s average once the upload budget is on, then an Auto
   * encode whose player plays its first-listed 480p. Answers the encode.
   */
  StreamSession playFirstListedEncodeBesideAnActiveCopy() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    segmentStore.addSegment(session.getRegistration(), "480p/segment0.m4s", new byte[] {1});
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    return session;
  }

  void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    accepted(
        serverSettings.changeUploadBudget(
            AuthenticatedIdentityFixture.accountScopedBuilder().build(),
            Optional.of(megabitsPerSecond)));
  }

  /** The playlist path of each variant that the budget leaves in, in the order of the playlist. */
  static List<String> listedVariants(StreamSession session, UploadBudget budget) {
    return new HlsPlaylistService(streamingProperties(), budget)
        .generateMultivariantPlaylist(session, "t")
        .lines()
        .filter(line -> !line.startsWith("#"))
        .map(line -> line.substring(0, line.indexOf('?')))
        .toList();
  }

  double withheldVariants() {
    return meters.get("streamarr.streaming.upload_budget_withheld_variants").counter().count();
  }

  PlaybackSessionService logicalPlayback() {
    return PlaybackSessionService.builder()
        .eventPublisher(_ -> {})
        .streamingService(service)
        .authorityGate(authorityGate)
        .executor(Runnable::run)
        .maximumFormatAttempts(2)
        .build();
  }

  StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return StartPlaybackSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(seedMediaFile().getId())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(defaultOptions())
        .capabilityDeclaration(defaultDeclarationBuilder().build())
        .networkRoute(NetworkRoute.INTERNET);
  }

  PlaybackFormatAttempt startPlayback(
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

  /** Stores the segment, then wakes the requests held on its variant, as a worker's upload does. */
  void upload(StreamSession session, String variantLabel, String segmentName) {
    segmentStore.addSegment(session.getRegistration(), segmentName, new byte[] {1});
    transcodeExecutor.heldSegmentRequests().wakeVariant(session.getRegistration(), variantLabel);
  }

  /** Stores the default variant's first segment and credits it to the running job attempt. */
  void publishFirstSegmentFromTheRunningAttempt(StreamSession session) {
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    mediaSegmentPublications.onMediaSegmentPublished(
        MediaSegmentPublishedEvent.builder()
            .registration(session.getRegistration())
            .jobAttemptId(session.getHandle().orElseThrow().attemptId())
            .variantLabel(StreamSession.defaultVariant())
            .segmentIndex(0)
            .executionTarget(ExecutionTargetId.LOCAL)
            .build());
  }

  /**
   * Stores the first segments of a ladder variant when its job attempt starts, so a request of it
   * answers at once. A request of a variant that did not start answers as unrecoverable.
   */
  void storeFirstSegmentsAsEachLadderVariantStarts() {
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

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings("java:S1068")
  static class StreamSessionServiceRigBuilder {
    private PlaybackLanguagePreferences languagePreferences = noLanguagePreferences();
    private FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
    private FakeMediaFileContainerInfoRepository probeResults = probeResultsWithADefaultProbe();
    private FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
    private FakeSegmentStore segmentStore = new FakeSegmentStore();
    private FakeRuntimeStreamSessionRegistry runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry();
    private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
    private FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
    private ServerSettingsService serverSettings = defaultServerSettings();
    private SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private static FakeMediaFileContainerInfoRepository probeResultsWithADefaultProbe() {
      var probeResults = new FakeMediaFileContainerInfoRepository();
      probeResults.setDefaultProbe(
          defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).build());
      return probeResults;
    }
  }
}
