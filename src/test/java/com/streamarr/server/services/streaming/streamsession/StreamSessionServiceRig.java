package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session service over fakes with 6 s segments. A media file has the default probe at
 * 23.976 fps until a test stores another. {@code toBuilder} builds a second service, which shares
 * every exposed fake but has its own coordinator and its own memory of left variants.
 */
final class StreamSessionServiceRig {

  private final PlaybackLanguagePreferences languagePreferences;
  private final FakeMediaFileRepository mediaFiles;
  private final FakeMediaFileContainerInfoRepository probeResults;
  private final FakeTranscodeExecutor transcodeExecutor;
  private final FakeSegmentStore segmentStore;
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<StreamSessionRegistration> sessionMutex;
  private final FakePlaybackAuthorityGate authorityGate;
  private final SimpleMeterRegistry meters;
  private final SegmentDeliveryCoordinator coordinator;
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
      @NonNull SimpleMeterRegistry meters) {
    this.languagePreferences = languagePreferences;
    this.mediaFiles = mediaFiles;
    this.probeResults = probeResults;
    this.transcodeExecutor = transcodeExecutor;
    this.segmentStore = segmentStore;
    this.runtimeRegistry = runtimeRegistry;
    this.sessionMutex = sessionMutex;
    this.authorityGate = authorityGate;
    this.meters = meters;
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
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
    service =
        streamSessionServiceBuilder()
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(authorityGate)
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .sessionMedia(
                new SessionMediaChooser(
                    languagePreferences, (_, _) -> StreamSessionSubtitles.none()))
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

  SegmentDeliveryCoordinator coordinator() {
    return coordinator;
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
    private SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private static FakeMediaFileContainerInfoRepository probeResultsWithADefaultProbe() {
      var probeResults = new FakeMediaFileContainerInfoRepository();
      probeResults.setDefaultProbe(
          defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).build());
      return probeResults;
    }
  }
}
