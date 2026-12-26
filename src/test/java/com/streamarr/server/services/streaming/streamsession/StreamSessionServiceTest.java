package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.newStreamSessionCommandBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Service Tests")
class StreamSessionServiceTest {

  private StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileRepository mediaFileRepository = rig.mediaFiles();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final FakePlaybackAuthorityGate authorityGate = rig.authorityGate();
  private StreamSessionService service = rig.service();
  private MediaSegmentPublicationListener publications = rig.mediaSegmentPublications();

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

  private static Stream<Arguments> probesWithoutAMediaSegment() {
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
    runtimeRegistry.register(session);

    service.endStreamSession(session.getRegistration());

    assertThat(runtimeRegistry.findById(session.getStreamSessionId())).isEmpty();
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

  private static Stream<Arguments> endsOfAnIdleSession() {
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

  // The worker holds the job attempt back, because it stored far more than its viewer has played.
  @Test
  @DisplayName(
      "Should release the job attempt that a worker holds back when the look-up after its accepted"
          + " startup fails")
  void shouldReleaseTheJobAttemptThatAWorkerHoldsBackWhenTheLookUpAfterItsAcceptedStartupFails() {
    var registry = new FailingLookUpAfterAcceptedStartup();
    service = serviceWith(transcodeExecutor, registry);
    var command =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions())
            .build();

    assertThatThrownBy(() -> service.createSession(command))
        .hasMessage("Simulated registry look-up failure");

    assertThat(transcodeExecutor.holdBacks())
        .extracting(sent -> sent.releaseAfterByJobAttempt().keySet())
        .containsExactly(Set.of(registry.failedAttemptId), Set.of());
  }

  @Test
  @DisplayName(
      "Should start a stream session again without the media segments of its failed start when"
          + " the look-up after the accepted startup failed")
  void shouldStartAStreamSessionAgainWithoutTheMediaSegmentsOfItsFailedStartWhenTheLookUpFailed() {
    var registry = new FailingLookUpAfterAcceptedStartup();
    service = serviceWith(transcodeExecutor, registry);
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();

    assertThatThrownBy(() -> service.createSession(command))
        .hasMessage("Simulated registry look-up failure");

    var again =
        commandBuilder
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();
    var restarted = accepted(service.createSession(again));
    assertThat(restarted.getRegistration()).isEqualTo(again.registration());
    assertThat(restarted.runningJobAttempt(StreamSession.defaultVariant()).hasStored(0)).isFalse();
  }

  private void assertStartupRolledBack(FailingStartupTranscodeExecutor executor) {
    var attempted = executor.getAttemptedRequests().getFirst().registration();
    assertThat(runtimeRegistry.findById(attempted.streamSessionId())).isEmpty();
    assertThat(executor.getRunningCount()).isZero();
    assertThat(segmentStore.segmentExists(attempted, "startup.m4s")).isFalse();
    assertThat(executor.terminalFailure(attempted, StreamSession.defaultVariant())).isEmpty();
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

  // Fails once, looking up a stream session whose first job attempt the worker accepted. That job
  // attempt has already uploaded 90 s of media, and the viewer is at the start.
  private final class FailingLookUpAfterAcceptedStartup extends FakeRuntimeStreamSessionRegistry {

    private UUID failedAttemptId;

    @Override
    public Optional<StreamSession> findById(UUID sessionId) {
      var found = super.findById(sessionId);
      if (failedAttemptId != null || found.flatMap(StreamSession::getHandle).isEmpty()) {
        return found;
      }

      var session = found.get();
      failedAttemptId = session.getHandle().orElseThrow().attemptId();
      session.updatePlaybackState(0, PlaybackState.PAUSED);
      for (var index = 0; index < 15; index++) {
        uploadByTheFailedStart(session.getRegistration(), index);
      }

      throw new IllegalStateException("Simulated registry look-up failure");
    }

    private void uploadByTheFailedStart(StreamSessionRegistration registration, int index) {
      segmentStore.addSegment(registration, "segment" + index + ".m4s", new byte[] {1});
      publications.onMediaSegmentPublished(
          MediaSegmentPublishedEvent.builder()
              .registration(registration)
              .jobAttemptId(failedAttemptId)
              .variantLabel(StreamSession.defaultVariant())
              .segmentIndex(index)
              .executionTarget(ExecutionTargetId.LOCAL)
              .build());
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

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig =
        rig.toBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .runtimeRegistry(registry)
            .build();
    publications = rig.mediaSegmentPublications();
    return rig.service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private Optional<StreamSession> accessSession(StreamSession session) {
    return rig.accessSession(session);
  }
}
