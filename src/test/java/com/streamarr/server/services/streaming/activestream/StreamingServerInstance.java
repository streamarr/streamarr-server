package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.SessionProgressServiceFixture.timelineReportsFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.directplay.DirectPlayMetrics;
import com.streamarr.server.services.streaming.directplay.DirectPlaySourceService;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionAgainCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder;
import com.streamarr.server.services.streaming.playbacksession.UploadBudgetUseAnnouncer;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import com.streamarr.server.services.streaming.streamsession.ServerUploadBudget;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One of several server instances that share the server settings. Each has workers, stream sessions
 * and playback sessions of its own, and learns of another's streams only from a snapshot.
 */
final class StreamingServerInstance {

  private final StreamingProperties properties =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private final ServerInstance identity = new ServerInstance();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(workers)
          .segmentStore(segments)
          .properties(properties)
          .runtimeRegistry(registry)
          .heldRequests(workers.heldSegmentRequests())
          .eventPublisher(this::deliver)
          .build();
  private final ActiveStreamSnapshots snapshots;
  private final ServerUploadBudget uploadBudget;
  private final StreamingService streamSessions;
  private final PlaybackSessionService playback;
  private final SessionReaper reaper;
  private final SessionProgressService timelineReports;
  private final ActiveStreamService activeStreams;
  private final CapturingEventPublisher playbackChanges = new CapturingEventPublisher();
  private final UploadBudgetUseAnnouncer announcer;

  StreamingServerInstance(ServerSettingsService settings, Clock clock) {
    this(settings, clock, new FakeSessionProgressRepository());
  }

  StreamingServerInstance(
      ServerSettingsService settings, Clock clock, FakeSessionProgressRepository storedProgress) {
    snapshots = new ActiveStreamSnapshots(clock, new CapturingEventPublisher());
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(settings)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .otherInstances(snapshots)
            .properties(properties)
            .meterRegistry(meters)
            .build();
    streamSessions =
        streamSessionServiceBuilder()
            .uploadBudget(uploadBudget)
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(workers)
            .segmentStore(segments)
            .playbackProbeService(playbackProbeServiceBuilder(probes).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .build();
    playback = playbackServiceBuilder(streamSessions).build();
    reaper =
        SessionReaper.builder()
            .streamingService(streamSessions)
            .properties(properties)
            .producerLifecycle(rig.lifecycle())
            .playbackSessionService(playback)
            .serverSettings(settings)
            .sessionProgress(storedProgress)
            .otherHolders(snapshots)
            .segmentFolderSpace(() -> 1.0)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
    timelineReports = timelineReportsFor(registry, rig.lifecycle(), storedProgress);
    activeStreams =
        ActiveStreamService.builder()
            .playbackSessions(playback)
            .snapshots(snapshots)
            .jobAttemptControl(workers)
            .producerLifecycle(rig.lifecycle())
            .uploadBudget(uploadBudget)
            .build();
    announcer =
        UploadBudgetUseAnnouncer.builder()
            .serverSettings(settings)
            .playbackSessions(playback)
            .otherHolders(snapshots)
            .eventPublisher(playbackChanges)
            .containedFailures(new ContainedFailureMetrics(meters))
            .announcementExecutor(Runnable::run)
            .build();
  }

  private void deliver(Object event) {
    if (event instanceof StreamSessionSuspensionChangedEvent changed) {
      announcer.onStreamSessionSuspensionChanged(changed);
    }
  }

  /** A ServerAdmin saved the upload budget, here or at another server instance. */
  void announceASettingChange() {
    announcer.announceAfterASettingChange();
  }

  /** The playback session changes that this server instance announced. */
  CapturingEventPublisher playbackChanges() {
    return playbackChanges;
  }

  UploadBudgetUse uploadBudgetUseOf(StreamSession session) {
    return uploadBudget.useOf(session);
  }

  ServerInstance identity() {
    return identity;
  }

  ActiveStreamSnapshots snapshots() {
    return snapshots;
  }

  ActiveStreamService activeStreams() {
    return activeStreams;
  }

  /** A copy in Original of a 5 Mb/s source. */
  StreamSession play5MegabitCopy(StartPlaybackSessionCommandBuilder viewer) {
    probes.setDefaultProbe(defaultProbeBuilder().build());
    return play(viewer.options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build()));
  }

  StreamSession play5MegabitCopy() {
    return play5MegabitCopy(startPlaybackBuilder());
  }

  /**
   * An Auto encode that lists 480p first (1.6 Mb/s with audio), then 1080p (5.1 Mb/s), 720p (3.1
   * Mb/s) and 360p (0.9 Mb/s).
   */
  StreamSession playEncode(StartPlaybackSessionCommandBuilder viewer) {
    probes.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    return play(viewer);
  }

  StreamSession playEncode() {
    return playEncode(startPlaybackBuilder());
  }

  /** A direct play in Original of a 5 Mb/s source. */
  StreamSession play5MegabitDirectPlay(StartPlaybackSessionCommandBuilder viewer, Path source) {
    probes.setDefaultProbe(directPlayableProbeBuilder().build());
    var session =
        play(
            viewer
                .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
                .capabilityDeclaration(directPlayDeclarationBuilder().build()),
            source);
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    return session;
  }

  /** The gateway moved the direct play here, so a stream request starts it again (ADR 0119). */
  StreamSession startAgain(StreamSession leftElsewhere) {
    var session =
        directPlaySessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(leftElsewhere.getStreamSessionId()))
            .playbackSessionId(leftElsewhere.getPlaybackSessionId())
            .mediaFileId(leftElsewhere.getMediaFileId())
            .authority(leftElsewhere.getAuthority())
            .sourcePath(leftElsewhere.getSourcePath())
            .sourceContainer(leftElsewhere.getSourceContainer().orElseThrow())
            .mediaProbe(leftElsewhere.getMediaProbe())
            .networkRoute(leftElsewhere.getNetworkRoute())
            .build();
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(session.getPlaybackSessionId())
            .identity(identityFor(session.getAuthority()))
            .streamSession(session)
            .build());
    return session;
  }

  /** The viewer ends the playback session that this server instance holds. */
  void close(StreamSession session) {
    playback.close(
        new PlaybackSessionRequest(
            session.getPlaybackSessionId(), identityFor(session.getAuthority())));
  }

  private StreamSession play(StartPlaybackSessionCommandBuilder viewer) {
    return play(viewer, Path.of("/media/movies/test.mkv"));
  }

  private StreamSession play(StartPlaybackSessionCommandBuilder viewer, Path source) {
    var file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri(FilepathCodec.encode(source))
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    var started = acceptedPlayback(playback.start(viewer.mediaFileId(file.getId()).build()));
    assertThat(started.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) started.currentFormatAttempt()).session();
  }

  /** A stream session that a playback session keeps beside its current one, as a switch does. */
  void keepBesideTheCurrentStreamSession(StreamSession other) {
    registry.register(other);
  }

  void suspend(StreamSession session) {
    assertThat(rig.lifecycle().suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX))
        .isTrue();
  }

  /** The sweep that finds idle stream sessions. */
  void reapSessions() {
    reaper.reapSessions();
  }

  /** The player reports its timeline 30 seconds into the media. */
  void report(StreamSession session, PlaybackState state) {
    reportAt(session, 30, state);
  }

  /** The gateway sends the report here, whether or not this instance holds the stream session. */
  void reportAt(StreamSession session, int positionSeconds, PlaybackState state) {
    timelineReports.reportStreamSessionTimeline(
        identityFor(session.getAuthority()), session.getStreamSessionId(), positionSeconds, state);
  }

  /** The player of a direct play requests a part of the source file. */
  void requestSource(StreamSession session) {
    var mediaRoot = session.getSourcePath().getParent().toString();
    var sources =
        new DirectPlaySourceService(
            new RemoteTranscodeProperties(UUID.randomUUID(), mediaRoot),
            new DirectPlayMetrics(meters),
            rig.lifecycle());
    assertThat(streamSessions.accessSession(playbackRequest(session)).granted()).contains(session);
    try (var source = sources.open(session).orElseThrow()) {
      assertThat(source.length()).isPositive();
    }
  }

  /** The variant's job attempt ends, and no worker takes a replacement attempt. */
  void exhaust(StreamSession session, String variant) {
    var registration = session.getRegistration();
    var request =
        rig.lifecycle()
            .prepareRequestedVariant(
                registration,
                variant,
                SegmentNames.storedSegmentName(variant, SegmentNames.INITIALIZATION_SEGMENT_NAME));
    workers.markDead(session.getStreamSessionId(), variant);
    workers.refuseTarget(ExecutionTargetId.LOCAL);
    rig.lifecycle().recoverResolved(request);
    assertThat(session.getVariantHandle(variant).orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
  }

  /** The player asks for a segment that is not stored, so the server starts a job attempt again. */
  void resume(StreamSession session) {
    var next =
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .variantLabel(StreamSession.defaultVariant())
            .segmentName("segment2.m4s")
            .build();
    assertThat(rig.lifecycle().recoverResolved(next).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(session.isSuspended()).isFalse();
  }

  /** The player asks for a segment that the server still stores, which starts no job attempt. */
  void playStoredSegment(StreamSession session, String variant, String segmentName) {
    var storedName = SegmentNames.storedSegmentName(variant, segmentName);
    segments.addSegment(session.getRegistration(), storedName, new byte[] {1});
    var started = workers.getStartedRequests().size();
    assertThat(rig.coordinator().deliver(session.getRegistration(), variant, storedName))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(workers.getStartedRequests()).hasSize(started);
  }

  void playStoredSegment(StreamSession session, String segmentName) {
    playStoredSegment(session, StreamSession.defaultVariant(), segmentName);
  }

  /** The player asks for a segment of an audio rendition that the server still stores. */
  void playStoredAudioSegment(StreamSession session) {
    var name = SegmentNames.storedAudioRenditionSegmentName(1, "segment0.m4s");
    segments.addSegment(session.getRegistration(), name, new byte[] {1});
    assertThat(
            rig.coordinator().deliverAudioRendition(session.getRegistration(), 1, "segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  /** The player asks for a segment that is not stored, before a job attempt starts for it. */
  void requestMissingSegment(StreamSession session) {
    rig.lifecycle()
        .prepareRequestedVariant(
            session.getRegistration(), StreamSession.defaultVariant(), "segment2.m4s");
    assertThat(session.isSuspended()).isTrue();
  }

  /** The player plays one variant and seeks far ahead in another, and no worker has a job slot. */
  void switchWithoutAJobSlot(StreamSession session, String from, String to) {
    playStoredSegment(session, from, "segment0.m4s");
    workers.limitJobSlots(0);
    rig.lifecycle()
        .prepareRequestedVariant(
            session.getRegistration(), to, SegmentNames.storedSegmentName(to, "segment20.m4s"));
    assertThat(session.getVariantHandles()).containsOnlyKeys(from);
    assertThat(session.isSuspended()).isTrue();
  }

  /** The snapshot that this server instance publishes now, as another process reads its bytes. */
  ActiveStreamsSnapshot snapshot() {
    try {
      return ActiveStreamsSnapshot.parseFrom(
          ActiveStreamSnapshotMessages.snapshotOf(identity.id(), activeStreams.localActiveStreams())
              .toByteArray());
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("The snapshot does not parse", e);
    }
  }

  void receive(ActiveStreamsSnapshot snapshot) {
    snapshots.keep(
        UUID.fromString(snapshot.getServerInstanceId()),
        ActiveStreamSnapshotMessages.activeStreamsOf(snapshot));
  }

  List<String> listedVariants(StreamSession session) {
    return new HlsPlaylistService(properties, uploadBudget)
        .generateMultivariantPlaylist(session, "t")
        .lines()
        .filter(line -> !line.startsWith("#"))
        .map(line -> line.substring(0, line.indexOf('/')))
        .toList();
  }

  double internetStreamsBitrate() {
    return meters.get("streamarr.streaming.internet_streams_bitrate").gauge().value();
  }

  double activeInternetStreams() {
    return meters
        .get("streamarr.streaming.active_streams")
        .tag("network_route", "internet")
        .gauge()
        .value();
  }
}
