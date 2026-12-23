package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.newStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.playbacksession.StreamingShutdownHook;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Unserved Segment Counting Tests")
class UnservedSegmentCountingTest {

  private static final Duration SESSION_TIMEOUT = Duration.ofSeconds(60);

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final MutableClock clock = new MutableClock();
  private FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private StreamingProperties properties;
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;
  private UnservedSegments unservedSegments;
  private StreamSessionService service;

  @BeforeEach
  void setUp() {
    startServer();
  }

  // Builds the server from the fakes that the fields hold, so a test replaces one and starts again.
  private void startServer() {
    properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(SESSION_TIMEOUT)
            .build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .meterRegistry(meters)
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    unservedSegments = rig.unservedSegments();
    var probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    service =
        streamSessionServiceBuilder()
            .mediaFileRepository(mediaFiles)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(lifecycle)
            .deliveryCoordinator(coordinator)
            .unservedSegments(unservedSegments)
            .meterRegistry(meters)
            .build();
  }

  @Test
  @DisplayName(
      "Should count one unserved segment with the cause session_ended when a stream session with"
          + " two stored segments, one of them served, ends")
  void
      shouldCountOneUnservedSegmentAsSessionEndedWhenASessionWithOneOfTwoStoredSegmentsServedEnds() {
    var session = startStreamSession();
    store(session, 0);
    store(session, 1);
    serve(session, 0);

    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count the stream session's unserved segment when it ends after a duplicate"
          + " registration of its ID was refused")
  void shouldCountTheSessionsUnservedSegmentWhenItEndsAfterADuplicateRegistrationWasRefused() {
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()));
    var session = accepted(service.createSession(commandBuilder.build()));
    store(session, 0);
    var duplicate =
        commandBuilder
            .registration(StreamSessionRegistration.forStartOf(session.getStreamSessionId()))
            .build();

    assertThatThrownBy(() -> service.createSession(duplicate))
        .isInstanceOf(IllegalStateException.class);
    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count a stream session's unserved segments when the session ends although stopping"
          + " its job attempts failed")
  void shouldCountAStreamSessionsUnservedSegmentsWhenItEndsAlthoughStoppingItsJobAttemptsFailed() {
    var session = startStreamSession();
    var registration = session.getRegistration();
    store(session, 0);
    transcodeExecutor.failOnStop(session.getStreamSessionId());

    assertThatThrownBy(() -> service.endStreamSession(registration))
        .isInstanceOf(TranscodeException.class);

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count a stream session's unserved segments when the session ends although deleting"
          + " its segments failed")
  void shouldCountAStreamSessionsUnservedSegmentsWhenItEndsAlthoughDeletingItsSegmentsFailed() {
    segmentStore = new DeletionFailingSegmentStore();
    startServer();
    var session = startStreamSession();
    var registration = session.getRegistration();
    store(session, 0);

    assertThatThrownBy(() -> service.endStreamSession(registration))
        .isInstanceOf(UncheckedIOException.class);

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count no unserved segment when a request was answered with a segment before the"
          + " segment was announced as stored")
  void shouldCountNoUnservedSegmentWhenARequestWasAnsweredBeforeItsSegmentWasAnnouncedAsStored() {
    var session = startStreamSession();
    var name = storeWithoutAnnouncing(session, 0);
    serve(session, 0);
    announceStored(session, name);

    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count no unserved segment when a job attempt stores a served segment again under"
          + " its name")
  void shouldCountNoUnservedSegmentWhenAJobAttemptStoresAServedSegmentAgainUnderItsName() {
    var session = startStreamSession();
    var name = store(session, 0);
    serve(session, 0);
    announceStored(session, name);

    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count an unserved segment once when job attempts stored it twice under its name")
  void shouldCountAnUnservedSegmentOnceWhenJobAttemptsStoredItTwiceUnderItsName() {
    var session = startStreamSession();
    var name = store(session, 0);
    announceStored(session, name);

    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count unserved segments with the cause disk_pressure_eviction when the reaper evicts"
          + " an idle stream session from a nearly full segment folder")
  void shouldCountUnservedSegmentsAsDiskPressureEvictionWhenTheReaperEvictsAnIdleStreamSession() {
    var session = startStreamSession();
    store(session, 0);
    store(session, 1);
    serve(session, 0);
    session.setLastAccessedAt(clock.instant().minus(Duration.ofMinutes(5)));

    reaperOfANearlyFullSegmentFolder().reapSessions();

    assertThat(unservedSegments("disk_pressure_eviction")).isEqualTo(1);
    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count unserved segments with the cause session_ended when the reaper ends an expired"
          + " stream session")
  void shouldCountUnservedSegmentsAsSessionEndedWhenTheReaperEndsAnExpiredStreamSession() {
    var session = startStreamSession();
    store(session, 0);
    store(session, 1);
    serve(session, 0);
    session.setLastAccessedAt(clock.instant().minus(Duration.ofMinutes(61)));

    reaperOfANearlyFullSegmentFolder().reapSessions();

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
    assertThat(unservedSegments("disk_pressure_eviction")).isZero();
  }

  @Test
  @DisplayName(
      "Should count unserved segments with the cause session_start_failed when a stream session's"
          + " start fails after its job attempt stored a segment")
  void shouldCountUnservedSegmentsAsSessionStartFailedWhenAStartFailsAfterAJobAttemptStoredOne() {
    transcodeExecutor = new StoringThenFailingExecutor();
    startServer();
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID()).build();

    assertThatThrownBy(() -> service.createSession(command)).isInstanceOf(TranscodeException.class);

    assertThat(unservedSegments("session_start_failed")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count unserved segments with the cause server_shutdown when the shutdown hook ends a"
          + " playback session's stream session")
  void shouldCountUnservedSegmentsAsServerShutdownWhenTheShutdownHookEndsAPlaybacksStreamSession() {
    var playback = playbackServiceBuilder(service).clock(clock).build();
    var started =
        acceptedPlayback(
            playback.start(startPlaybackBuilder().mediaFileId(seedMediaFile().getId()).build()));
    var session = registry.findById(started.currentFormatAttempt().streamSessionId()).orElseThrow();
    store(session, 0);
    store(session, 1);
    serve(session, 0);

    new StreamingShutdownHook(service, playback, unservedSegments).onShutdown();

    assertThat(unservedSegments("server_shutdown")).isEqualTo(1);
    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count unserved segments with the cause server_shutdown when the server stops while a"
          + " stream session that nothing ended still stores segments")
  void shouldCountUnservedSegmentsAsServerShutdownWhenTheServerStopsWhileASessionStoresSegments() {
    var session = startStreamSession();
    store(session, 0);
    store(session, 1);
    serve(session, 0);

    unservedSegments.serverShutsDown();

    assertThat(unservedSegments("server_shutdown")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count a stream session's unserved segments once when the session ends after the"
          + " server's shutdown counted them")
  void shouldCountAStreamSessionsUnservedSegmentsOnceWhenTheSessionEndsAfterShutdownCountedThem() {
    var session = startStreamSession();
    store(session, 0);
    unservedSegments.serverShutsDown();

    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("server_shutdown")).isEqualTo(1);
    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count nothing when a media segment is announced after its stream session ended")
  void shouldCountNothingWhenAMediaSegmentIsAnnouncedAfterItsStreamSessionEnded() {
    var session = startStreamSession();
    service.endStreamSession(session.getRegistration());

    announceStored(session, storedName(session, 0));
    unservedSegments.serverShutsDown();

    assertThat(unservedSegments("session_ended")).isZero();
    assertThat(unservedSegments("server_shutdown")).isZero();
  }

  @Test
  @DisplayName(
      "Should count no unserved segment for a restarted stream session when a media segment from"
          + " before the restart is announced late")
  void shouldCountNothingForARestartWhenASegmentFromBeforeItIsAnnouncedLate() {
    var ended = startStreamSession();
    service.endStreamSession(ended.getRegistration());
    var restarted = startAgain(ended);

    announceStored(ended, storedName(ended, 0));
    service.endStreamSession(restarted.getRegistration());

    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count a restarted stream session's segment as unserved when only a request from"
          + " before the restart asked for it")
  void shouldCountARestartsSegmentWhenOnlyARequestFromBeforeTheRestartAskedForIt() {
    var ended = startStreamSession();
    registry.afterNextLookUp(() -> {
      service.endStreamSession(ended.getRegistration());
      store(startAgain(ended), 0);
    });

    var delivery =
        coordinator.deliver(ended.getRegistration(), firstVariant(ended), storedName(ended, 0));
    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    service.endStreamSession(registry.registrationOf(ended.getStreamSessionId()));

    assertThat(unservedSegments("session_ended")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count no unserved segment for a restarted stream session when it serves the segment"
          + " that a request from before the restart did not get")
  void shouldCountNothingForARestartWhenItServesTheSegmentThatAnEarlierRequestDidNotGet() {
    var ended = startStreamSession();
    service.endStreamSession(ended.getRegistration());
    var restarted = startAgain(ended);
    store(restarted, 0);
    coordinator.deliver(ended.getRegistration(), firstVariant(ended), storedName(ended, 0));

    serve(restarted, 0);
    service.endStreamSession(restarted.getRegistration());

    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count a restarted stream session's segment as unserved when a request from before"
          + " the restart read its own segment and was answered only after the restart")
  void shouldCountARestartsSegmentWhenAnEarlierRequestIsAnsweredWithItsOwnSegmentAfterTheRestart() {
    var store = new ReadPausingSegmentStore();
    segmentStore = store;
    startServer();
    var ended = startStreamSession();
    store(ended, 0);
    store.afterNextRead(() -> {
      service.endStreamSession(ended.getRegistration());
      store(startAgain(ended), 0);
    });

    serve(ended, 0);
    var countedForTheEndedStart = unservedSegments("session_ended");
    service.endStreamSession(registry.registrationOf(ended.getStreamSessionId()));

    assertThat(unservedSegments("session_ended") - countedForTheEndedStart).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count nothing when a direct-play stream session starts again and ends, although a"
          + " media segment was announced for it")
  void shouldCountNothingWhenADirectPlaySessionStartsAgainAndEnds() {
    var session = directPlaySessionBuilder().build();
    assertThat(service.startAgain(session)).isTrue();

    announceStored(session, "segment0.m4s");
    service.endStreamSession(session.getRegistration());

    assertThat(unservedSegments("session_ended")).isZero();
  }

  @Test
  @DisplayName(
      "Should count nothing at the server's shutdown when a stream session ended right after its"
          + " restart registered it and a media segment of it is announced late")
  void shouldCountNothingAtShutdownWhenASessionEndedRightAfterItsRestartRegisteredIt() {
    var session = defaultLadderSessionBuilder().build();
    mutexes.afterThisThreadsNextUnlock(() -> service.endStreamSession(session.getRegistration()));
    assertThat(service.startAgain(session)).isTrue();

    announceStored(session, storedName(session, 0));
    unservedSegments.serverShutsDown();

    assertThat(unservedSegments("server_shutdown")).isZero();
  }

  @Test
  @DisplayName(
      "Should count nothing at the server's shutdown when a stream session ended right after its"
          + " first start registered it and a media segment of it is announced late")
  void shouldCountNothingAtShutdownWhenASessionEndedRightAfterItsFirstStartRegisteredIt() {
    var ended = new AtomicReference<StreamSession>();
    var registration = StreamSessionRegistration.forNewStreamSession();
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .registration(registration)
            .build();
    mutexes.afterThisThreadsNextUnlock(() -> {
      ended.set(registry.find(registration).orElseThrow());
      service.endStreamSession(registration);
    });
    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    announceStored(ended.get(), storedName(ended.get(), 0));
    unservedSegments.serverShutsDown();

    assertThat(unservedSegments("server_shutdown")).isZero();
  }

  private double unservedSegments(String cause) {
    return meters.counter("streamarr.streaming.unserved_segments", "cause", cause).count();
  }

  // An encode with a ladder, whose first-listed variant's job attempt runs.
  private StreamSession startStreamSession() {
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID()).build();
    return accepted(service.createSession(command));
  }

  private StreamSession startAgain(StreamSession ended) {
    var restarted =
        defaultLadderSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
            .variants(ended.getVariants())
            .build();
    assertThat(service.startAgain(restarted)).isTrue();
    return restarted;
  }

  private MediaFile seedMediaFile() {
    return mediaFiles.save(
        MediaFile.builder()
            .filepathUri("file:///media/movies/test.mkv")
            .filename("test.mkv")
            .status(MediaFileStatus.MATCHED)
            .size(1_000_000L)
            .build());
  }

  private static String firstVariant(StreamSession session) {
    return session.getVariants().getFirst().label();
  }

  // The name under which the segment store keeps the first-listed variant's media segment.
  private static String storedName(StreamSession session, int segmentIndex) {
    return SegmentNames.storedSegmentName(
        firstVariant(session), SegmentNames.mediaSegmentName(segmentIndex));
  }

  // Stores the media segment and announces it, as a worker's completed upload does.
  private String store(StreamSession session, int segmentIndex) {
    var name = storeWithoutAnnouncing(session, segmentIndex);
    announceStored(session, name);
    return name;
  }

  private String storeWithoutAnnouncing(StreamSession session, int segmentIndex) {
    var name = storedName(session, segmentIndex);
    segmentStore.addSegment(session.getRegistration(), name, new byte[] {1});
    return name;
  }

  private void announceStored(StreamSession session, String storedSegmentName) {
    unservedSegments.onMediaSegmentStored(
        new MediaSegmentStoredEvent(session.getRegistration(), storedSegmentName));
  }

  // Answers a viewer's request for the media segment and reads the answer to its end.
  private void serve(StreamSession session, int segmentIndex) {
    var delivery =
        coordinator.deliver(
            session.getRegistration(), firstVariant(session), storedName(session, segmentIndex));
    assertThat(StoredSegments.bytes(delivery)).containsExactly(1);
  }

  private SessionReaper reaperOfANearlyFullSegmentFolder() {
    return SessionReaper.builder()
        .streamingService(service)
        .properties(properties)
        .producerLifecycle(lifecycle)
        .playbackSessionService(playbackServiceBuilder(service).clock(clock).build())
        .serverSettings(defaultServerSettings())
        .segmentFolderSpace(() -> 0.05)
        .meterRegistry(meters)
        .containedFailures(new ContainedFailureMetrics(meters))
        .clock(clock)
        .build();
  }

  private static final class DeletionFailingSegmentStore extends FakeSegmentStore {

    @Override
    public void deleteSegmentsOf(StreamSessionRegistration registration) {
      throw new UncheckedIOException(new IOException("The segment folder is read-only"));
    }
  }

  // Runs the callback after a read found a segment, before the request is answered with it.
  private static final class ReadPausingSegmentStore extends FakeSegmentStore {

    private final AtomicReference<Runnable> afterNextRead = new AtomicReference<>();

    private void afterNextRead(Runnable callback) {
      afterNextRead.set(callback);
    }

    @Override
    public Optional<StoredSegment> openSegment(
        StreamSessionRegistration registration, String segmentName) {
      var opened = super.openSegment(registration, segmentName);
      Optional.ofNullable(afterNextRead.getAndSet(null)).ifPresent(Runnable::run);
      return opened;
    }
  }

  // Stores a media segment of the job attempt's variant and announces it, as the upload of a
  // worker that started the job attempt does, then fails the start.
  private final class StoringThenFailingExecutor extends FakeTranscodeExecutor {

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      var name =
          SegmentNames.storedSegmentName(request.variantLabel(), SegmentNames.mediaSegmentName(0));
      segmentStore.addSegment(request.registration(), name, new byte[] {1});
      unservedSegments.onMediaSegmentStored(
          new MediaSegmentStoredEvent(request.registration(), name));
      throw new TranscodeException("The worker disconnected during the start");
    }
  }
}
