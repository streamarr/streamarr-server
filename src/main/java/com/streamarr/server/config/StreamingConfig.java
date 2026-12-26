package com.streamarr.server.config;

import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.media.LearnedStreamEndRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.concurrency.MutexFactoryProvider;
import com.streamarr.server.services.concurrency.NanoClock;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.JobAttemptPauseCommands;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentFolderSpace;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.AudioRenditionWakeListener;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.local.FileStoreSegmentFolderSpace;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.local.SegmentFolderLeftovers;
import com.streamarr.server.services.streaming.playbacksession.OtherHolders;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.playbacksession.SubtitleExtractionAnnouncer;
import com.streamarr.server.services.streaming.playbacksession.UploadBudgetUseAnnouncer;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.signed.StreamRequestSizeLimit;
import com.streamarr.server.services.streaming.streamsession.HardwareEncoderFailureListener;
import com.streamarr.server.services.streaming.streamsession.JobAttemptPauser;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.services.streaming.streamsession.LearnedStreamEndListener;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.ShortCopyListener;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StreamingConfig {

  @Bean
  public StreamUrlLimit streamUrlLimit(
      SignedDecisionsService signedDecisions, ServerProperties serverProperties) {
    return new StreamRequestSizeLimit(
        signedDecisions, () -> serverProperties.getMaxHttpRequestHeaderSize().toBytes());
  }

  @Bean
  public PlaybackSessionService playbackSessionService(
      StreamingService streamingService,
      StreamUrlLimit streamUrlLimit,
      PlaybackAuthorityGate authorityGate,
      StreamingProperties properties,
      ApplicationEventPublisher eventPublisher) {
    return PlaybackSessionService.builder()
        .streamingService(streamingService)
        .streamUrlLimit(streamUrlLimit)
        .eventPublisher(eventPublisher)
        .authorityGate(authorityGate)
        .maximumFormatAttempts(properties.maxFormatAttempts())
        .build();
  }

  @Bean
  public LocalSegmentStore segmentStore(StreamingProperties properties) {
    // The store creates the folder, so the server decides whether it owns a folder that exists.
    // Nothing uses the store before this method returns, so the folder holds nothing of it yet.
    var store = new LocalSegmentStore(Path.of(properties.segmentBasePath()));
    properties
        .ownedSegmentFolder()
        .ifPresent(segmentFolder -> new SegmentFolderLeftovers(segmentFolder).delete());
    return store;
  }

  @Bean
  public SegmentFolderSpace segmentFolderSpace(StreamingProperties properties) {
    return new FileStoreSegmentFolderSpace(Path.of(properties.segmentBasePath()));
  }

  @Bean
  public NanoClock nanoClock() {
    return System::nanoTime;
  }

  @Bean
  public RuntimeStreamSessionRegistry runtimeStreamSessionRegistry() {
    return new InMemoryStreamSessionRegistry();
  }

  @Bean
  public JobAttemptPauser jobAttemptPauser(
      JobAttemptControl jobAttemptControl,
      JobAttemptPauseCommands pauseCommands,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      HeldSegmentRequests heldSegmentRequests,
      MeterRegistry meterRegistry) {
    return JobAttemptPauser.builder()
        .jobAttemptControl(jobAttemptControl)
        .pauseCommands(pauseCommands)
        .properties(properties)
        .runtimeRegistry(runtimeRegistry)
        .heldRequests(heldSegmentRequests)
        .meterRegistry(meterRegistry)
        .build();
  }

  @Bean
  public ProducerLifecycleService producerLifecycleService(
      ConnectedWorkers connectedWorkers,
      JobAttemptControl jobAttemptControl,
      SegmentStore segmentStore,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      MutexFactoryProvider mutexFactoryProvider,
      ApplicationEventPublisher eventPublisher,
      JobAttemptPauser jobAttemptPauser,
      UnservedSegments unservedSegments) {
    return ProducerLifecycleService.builder()
        .connectedWorkers(connectedWorkers)
        .jobAttemptControl(jobAttemptControl)
        .segmentStore(segmentStore)
        .properties(properties)
        .runtimeRegistry(runtimeRegistry)
        .sessionMutex(mutexFactoryProvider.getMutexFactory())
        .eventPublisher(eventPublisher)
        .jobAttemptPauser(jobAttemptPauser)
        .unservedSegments(unservedSegments)
        .build();
  }

  @Bean
  public JobAttemptProgressListener jobAttemptProgressListener(
      ProducerLifecycleService producerLifecycleService) {
    return new JobAttemptProgressListener(producerLifecycleService);
  }

  @Bean
  public MediaSegmentPublicationListener mediaSegmentPublicationListener(
      RuntimeStreamSessionRegistry runtimeStreamSessionRegistry,
      JobAttemptPauser jobAttemptPauser) {
    return new MediaSegmentPublicationListener(runtimeStreamSessionRegistry, jobAttemptPauser);
  }

  @Bean
  public AudioRenditionWakeListener audioRenditionWakeListener(
      HeldSegmentRequests heldSegmentRequests) {
    return new AudioRenditionWakeListener(heldSegmentRequests);
  }

  @Bean
  public ShortCopyListener shortCopyListener(
      ProducerLifecycleService producerLifecycleService, ApplicationEventPublisher eventPublisher) {
    return new ShortCopyListener(producerLifecycleService, eventPublisher);
  }

  @Bean
  public HardwareEncoderFailureListener hardwareEncoderFailureListener(
      ProducerLifecycleService producerLifecycleService, ApplicationEventPublisher eventPublisher) {
    return new HardwareEncoderFailureListener(producerLifecycleService, eventPublisher);
  }

  @Bean
  public SubtitleExtractionAnnouncer subtitleExtractionAnnouncer(
      PlaybackSessionService playbackSessions,
      ReplacementSubtitleTracks replacementTracks,
      ApplicationEventPublisher eventPublisher,
      ContainedFailureMetrics containedFailures) {
    return SubtitleExtractionAnnouncer.builder()
        .playbackSessions(playbackSessions)
        .replacementTracks(replacementTracks)
        .eventPublisher(eventPublisher)
        .containedFailures(containedFailures)
        .build();
  }

  @Bean
  public UploadBudgetUseAnnouncer uploadBudgetUseAnnouncer(
      ServerSettingsService serverSettings,
      PlaybackSessionService playbackSessions,
      OtherHolders otherHolders,
      ApplicationEventPublisher eventPublisher,
      ContainedFailureMetrics containedFailures) {
    return UploadBudgetUseAnnouncer.builder()
        .serverSettings(serverSettings)
        .playbackSessions(playbackSessions)
        .otherHolders(otherHolders)
        .eventPublisher(eventPublisher)
        .containedFailures(containedFailures)
        .build();
  }

  @Bean
  public LearnedStreamEndListener learnedStreamEndListener(
      RuntimeStreamSessionRegistry runtimeRegistry,
      LearnedStreamEndRepository learnedStreamEnds,
      ContainedFailureMetrics containedFailures) {
    return new LearnedStreamEndListener(runtimeRegistry, learnedStreamEnds, containedFailures);
  }

  @Bean
  public StreamingService streamingService(
      MediaFileRepository mediaFileRepository,
      ConnectedWorkers connectedWorkers,
      SegmentStore segmentStore,
      PlaybackProbeService playbackProbeService,
      TranscodeDecisionService transcodeDecisionService,
      QualityLadderService qualityLadderService,
      StreamingProperties properties,
      PlaybackAuthorityGate authorityGate,
      RuntimeStreamSessionRegistry runtimeRegistry,
      ProducerLifecycleService producerLifecycleService,
      SegmentDeliveryCoordinator segmentDeliveryCoordinator,
      UploadBudget uploadBudget,
      StreamUrlLimit streamUrlLimit,
      MeterRegistry meterRegistry,
      ServerSettingsService serverSettingsService,
      UnservedSegments unservedSegments,
      SessionMediaChooser sessionMedia) {
    return StreamSessionService.builder()
        .mediaFileRepository(mediaFileRepository)
        .connectedWorkers(connectedWorkers)
        .segmentStore(segmentStore)
        .playbackProbeService(playbackProbeService)
        .transcodeDecisionService(transcodeDecisionService)
        .qualityLadderService(qualityLadderService)
        .properties(properties)
        .authorityGate(authorityGate)
        .runtimeRegistry(runtimeRegistry)
        .producerLifecycle(producerLifecycleService)
        .deliveryCoordinator(segmentDeliveryCoordinator)
        .uploadBudget(uploadBudget)
        .streamUrlLimit(streamUrlLimit)
        .meterRegistry(meterRegistry)
        .serverSettings(serverSettingsService)
        .unservedSegments(unservedSegments)
        .sessionMedia(sessionMedia)
        .build();
  }
}
