package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.abrSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultVariantBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.sessionWithDurationBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264NotKeyframeVerified;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.exceptions.PlaybackLockOrderException;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.FakeTranscodeExecutor.HeldBack;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Producer Lifecycle Service Tests")
class ProducerLifecycleServiceTest {

  // Where the uploads of a job attempt that no worker runs any more come from.
  private static final ExecutionTargetId DEPARTED_WORKER = new ExecutionTargetId("departed-worker");

  private static final ExecutionTargetId LIBX264_WORKER = new ExecutionTargetId("libx264-worker");
  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");
  private static final ExecutionTargetId UNVERIFIED_LIBX264_WORKER =
      new ExecutionTargetId("unverified-libx264-worker");
  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String MP4 = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final String MATROSKA = "matroska,webm";
  private static final String MPEG_TS = "mpegts";

  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private SegmentDeliveryCoordinator coordinator;
  private MutableClock clock;
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ParkingMeterClock meterClock = new ParkingMeterClock();
  private SimpleMeterRegistry meters;

  @BeforeEach
  void setUp() {
    clock = new MutableClock();
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, meterClock);
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .meterRegistry(meters)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .sessionTimeout(Duration.ofSeconds(60))
                    .build())
            .clock(clock)
            .jobAttemptPauserClock(clock)
            .runtimeRegistry(runtimeRegistry)
            .eventPublisher(events)
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
  }

  @ParameterizedTest
  @CsvSource({"60, 1, 60.000", "60000, 1001, 59.940"})
  @DisplayName("Should use the chosen exact output rate when legacy probe timing disagrees")
  void shouldUseTheChosenExactOutputRateWhenLegacyProbeTimingDisagrees(
      int numerator, int denominator, String playlistRate) {
    var rate = new Fraction(numerator, denominator);
    var source =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(rate))
            .build();
    var session =
        defaultSessionBuilder()
            .transcodeDecision(
                TranscodeDecision.builder()
                    .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                    .videoCodecFamily("h264")
                    .audioDecision(AudioDecision.stereoAac())
                    .subtitleDecision(SubtitleDecision.exclude())
                    .videoSource(Optional.of(source))
                    .build())
            .variants(
                List.of(
                    defaultVariantBuilder()
                        .width(1920)
                        .height(1080)
                        .videoBitrate(5_000_000L)
                        .label(StreamSession.defaultVariant())
                        .frameRate(rate)
                        .build()))
            .build();
    lifecycle.register(session);
    var playlists =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF);

    lifecycle.startListedVariant(session, firstListedVariant(session));
    var playlist = playlists.generateMultivariantPlaylist(session, "test-token");
    var requests = transcodeExecutor.getStartedRequests();

    assertThat(requests).hasSize(1);
    SoftAssertions.assertSoftly(softly -> {
      softly.assertThat(playlist).contains(",FRAME-RATE=" + playlistRate);
      softly.assertThat(playlist).contains("avc1.64002A");
      softly.assertThat(requests.getFirst().outputFrameRate()).contains(rate);
      softly
          .assertThat(requests.getFirst().videoEncodeDecision().orElseThrow().codecString())
          .isEqualTo("avc1.64002A");
    });
  }

  @Test
  @DisplayName("Should refuse initial dispatch when the session is no longer registered")
  void shouldRefuseInitialDispatchWhenTheSessionIsNoLongerRegistered() {
    var session = defaultSessionBuilder().build();
    var firstListed = firstListedVariant(session);

    assertThatThrownBy(() -> lifecycle.startListedVariant(session, firstListed))
        .isInstanceOf(SessionNotFoundException.class);
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private StreamSession startedSession() {
    var session = defaultSessionBuilder().build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private void storeDefaultSegments(StreamSession session, int firstSegment, int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      segmentStore.addSegment(
          session.getRegistration(), "segment" + index + ".m4s", new byte[] {1});
    }
  }

  // Stores the media segments as uploads of the variant's running job attempt do: its progress
  // comes first, and the segments are credited to it.
  private void publishDefaultSegments(StreamSession session, int firstSegment, int lastSegment) {
    var attemptId = session.getHandle().orElseThrow().attemptId();
    reportProgressBefore(published(session, attemptId, firstSegment), lifecycle);
    storeDefaultSegments(session, firstSegment, lastSegment);
    for (var index = firstSegment; index <= lastSegment; index++) {
      publications.onMediaSegmentPublished(published(session, attemptId, index));
    }
  }

  // An upload comes from the worker that runs the variant, or from one that no longer runs it.
  private MediaSegmentPublishedEvent published(StreamSession session, UUID attemptId, int index) {
    var uploader =
        transcodeExecutor
            .runningExecutionTarget(session.getRegistration(), StreamSession.defaultVariant())
            .orElse(DEPARTED_WORKER);
    return MediaSegmentPublishedEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(attemptId)
        .variantLabel(StreamSession.defaultVariant())
        .segmentIndex(index)
        .executionTarget(uploader)
        .build();
  }

  private StreamSession startedLadderSession() {
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private StreamSession midTimelineSession() {
    var session = defaultSessionBuilder().build();
    lifecycle.register(session);
    session.setCurrentSegment(900);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private void suspendHandle(StreamSession session) {
    session.setHandle(mintHandle(1L, TranscodeStatus.SUSPENDED));
    transcodeExecutor.markDead(session.getStreamSessionId());
  }

  @Test
  @DisplayName(
      "Should announce no suspension change when a suspended stream session ends, because its end"
          + " has an event of its own")
  void shouldAnnounceNoSuspensionChangeWhenASuspendedStreamSessionEnds() {
    var session = startedSession();
    assertThat(suspend(session)).isTrue();
    events.clear();

    assertThat(lifecycle.removeSession(session.getRegistration())).contains(session);

    assertThat(events.getEventsOfType(StreamSessionSuspensionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should suspend and resume the stream session when a listener of its suspension change"
          + " fails")
  void shouldSuspendAndResumeTheStreamSessionWhenAListenerOfItsSuspensionChangeFails() {
    var session = startedSession();
    failWhilePublishingASuspensionChange();

    assertThat(suspend(session)).isTrue();
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "default")).isTrue();
  }

  @Test
  @DisplayName(
      "Should let another thread take the session mutex when a listener hears of the suspension")
  void shouldLetAnotherThreadTakeTheSessionMutexWhenAListenerHearsOfTheSuspension() {
    var session = startedSession();
    var takenMeanwhile = new CompletableFuture<Boolean>();
    events.whilePublishing(event -> {
      if (event instanceof StreamSessionSuspensionChangedEvent) {
        takenMeanwhile.complete(takesTheSessionMutex(session));
      }
    });

    assertThat(suspend(session)).isTrue();

    assertThat(takenMeanwhile).isCompletedWithValue(true);
  }

  @Test
  @DisplayName(
      "Should announce no suspension change when a listener suspends the stream session under the"
          + " session mutex and the request that holds the mutex resumes it")
  void shouldAnnounceNoSuspensionChangeWhenARequestResumesTheStreamSessionUnderTheSameMutex() {
    var session = startedLadderSession();
    var suspended = new ArrayDeque<Boolean>();
    events.whilePublishing(event -> {
      if (event instanceof RequestedVariantChangedEvent) {
        suspended.add(suspend(session));
      }
    });

    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment1.m4s");

    assertThat(suspended).containsExactly(true);
    assertThat(session.isSuspended()).isFalse();
    assertThat(events.getEventsOfType(StreamSessionSuspensionChangedEvent.class)).isEmpty();
  }

  private boolean suspend(StreamSession session) {
    return lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
  }

  private void failWhilePublishingASuspensionChange() {
    events.whilePublishing(event -> {
      if (event instanceof StreamSessionSuspensionChangedEvent) {
        throw new IllegalStateException("The listener failed");
      }
    });
  }

  // Suspends nothing, because the stream session was accessed after the cutoff.
  private boolean takesTheSessionMutex(StreamSession session) {
    try {
      BoundedTask.runWithin(
          BOUND,
          () -> lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.EPOCH));
      return true;
    } catch (AssertionError _) {
      return false;
    } catch (Exception e) {
      throw new AssertionError("The other thread failed", e);
    }
  }

  @Test
  @DisplayName("Should keep previously transcoded segments when relocating")
  void shouldKeepPreviouslyTranscodedSegmentsWhenRelocating() {
    var session = startedSession();
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // Segments are addressed on the absolute timeline, so earlier segments stay valid.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
    assertThat(StoredSegments.bytes(segmentStore, session.getRegistration(), "segment0.m4s"))
        .containsExactly(1);
  }

  @Test
  @DisplayName("Should not restart FFmpeg when segment already exists on disk")
  void shouldNotRestartFfmpegWhenSegmentAlreadyExistsOnDisk() {
    var session = startedSession();
    suspendHandle(session);
    segmentStore.addSegment(session.getRegistration(), "segment5.m4s", new byte[] {0x47});

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  @Test
  @DisplayName("Should answer that the session is gone when recovering a nonexistent session")
  void shouldAnswerThatTheSessionIsGoneWhenRecoveringANonexistentSession() {
    assertThat(recoverAt(UUID.randomUUID(), StreamSession.defaultVariant(), "segment0.m4s"))
        .isEqualTo(RecoveryResult.SESSION_GONE);
  }

  // A held request is the viewer's access, so the reaper never suspends a producer that a viewer
  // still waits on, however long a merged segment takes.
  @Test
  @DisplayName("Should keep the stream session from going idle while a held request waits on it")
  void shouldKeepTheStreamSessionFromGoingIdleWhileAHeldRequestWaitsOnIt() {
    var session = startedSession();
    session.setLastAccessedAt(clock.instant().minusSeconds(200));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getLastAccessedAt()).isEqualTo(clock.instant());
  }

  @Test
  @DisplayName("Should update last accessed time when resuming suspended session")
  void shouldUpdateLastAccessedTimeWhenResumingSuspendedSession() {
    var session = startedSession();
    suspendHandle(session);
    session.setLastAccessedAt(Instant.now().minusSeconds(200));
    var oldAccessTime = session.getLastAccessedAt();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    assertThat(session.getLastAccessedAt()).isAfter(oldAccessTime);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @ParameterizedTest(name = "{0} → startNumber={1}")
  @DisplayName("Should resume with correct start number when segment name encodes an index")
  @CsvSource({"segment0.m4s, 0", "segment5.m4s, 5", "segment12.m4s, 12", "720p/segment3.m4s, 3"})
  void shouldResumeWithCorrectStartNumberWhenSegmentNameEncodesIndex(
      String segmentName, int startNumber) {
    var session = startedSession();
    suspendHandle(session);

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), segmentName);

    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isEqualTo(startNumber);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(2);
  }

  @Test
  @DisplayName("Should not relocate a mid-timeline producer when an init segment is requested")
  void shouldNotRelocateMidTimelineProducerWhenInitSegmentIsRequested() {
    var session = midTimelineSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "init.mp4");

    // init.mp4 carries no index; it must never be read as segment 0 and drag the run to the top.
    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  @Test
  @DisplayName("Should resume a mid-timeline session at its own start when an init is requested")
  void shouldResumeMidTimelineSessionAtItsOwnStartWhenInitIsRequested() {
    var session = midTimelineSession();
    var suspended = session.getHandle().orElseThrow().withStatus(TranscodeStatus.SUSPENDED);
    session.setHandle(suspended);
    transcodeExecutor.markDead(session.getStreamSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "init.mp4");

    var resumed = startedSince(startedBefore);
    assertThat(resumed)
        .singleElement()
        .satisfies(request -> {
          assertThat(request.startSequenceNumber()).isEqualTo(900);
          assertThat(request.attemptId()).isNotEqualTo(suspended.attemptId());
        });
    assertThat(session.getHandle().orElseThrow())
        .satisfies(handle -> {
          assertThat(handle.status()).isEqualTo(TranscodeStatus.ACTIVE);
          assertThat(handle.attemptId()).isEqualTo(resumed.getFirst().attemptId());
        });
  }

  @Test
  @DisplayName("Should resume at beginning when segment name has no index")
  void shouldResumeAtBeginningWhenSegmentNameHasNoIndex() {
    var session = startedSession();
    suspendHandle(session);

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "init.mp4");

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isZero();
  }

  @Test
  @DisplayName(
      "Should resume only the requested variant when a suspended stream session with a ladder is resumed")
  void shouldResumeOnlyTheRequestedVariantWhenASuspendedStreamSessionWithALadderIsResumed() {
    var session = startedLadderSession();
    var suspendedAttempt = session.getVariantHandle("480p").orElseThrow().attemptId();
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), "480p", "480p/segment5.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(resumed -> {
          assertThat(resumed.variantLabel()).isEqualTo("480p");
          assertThat(resumed.startSequenceNumber()).isEqualTo(5);
          assertThat(resumed.attemptId()).isNotEqualTo(suspendedAttempt);
        });
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(session.getVariantHandle("480p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName(
      "Should start the job attempt at the last segment with source media when a request lies past"
          + " where a completed attempt reported that the source ended")
  void shouldStartTheJobAttemptAtTheLastSegmentWithSourceMediaWhenARequestLiesPastTheReportedEnd() {
    var session = startedLadderSession();
    lifecycle.settleCompletedJobAttempt(completionEndingEarly(session, "480p", 40));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), "480p", "480p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(relocated -> {
          assertThat(relocated.startSequenceNumber()).isEqualTo(40);
        });
  }

  @Test
  @DisplayName(
      "Should keep the job attempt that started at the last segment with source media when a later"
          + " request lies past the source's reported end")
  void shouldKeepTheJobAttemptAtTheLastSegmentWithSourceMediaWhenALaterRequestLiesPastTheEnd() {
    var session = startedLadderSession();
    lifecycle.settleCompletedJobAttempt(completionEndingEarly(session, "480p", 40));
    recoverAt(session.getStreamSessionId(), "480p", "480p/segment100.m4s");
    var paddingAttempt = session.getVariantHandle("480p").orElseThrow().attemptId();
    assertThat(transcodeExecutor.getStartedRequests().getLast())
        .satisfies(started -> {
          assertThat(started.attemptId()).isEqualTo(paddingAttempt);
          assertThat(started.startSequenceNumber()).isEqualTo(40);
        });
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), "480p", "480p/segment110.m4s");

    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.getVariantHandle("480p").orElseThrow().attemptId())
        .isEqualTo(paddingAttempt);
  }

  @Test
  @DisplayName(
      "Should start the job attempt at the requested segment when it holds source media before"
          + " the source's reported end")
  void shouldStartTheJobAttemptAtTheRequestedSegmentWhenItHoldsSourceMediaBeforeTheReportedEnd() {
    var session = startedLadderSession();
    lifecycle.settleCompletedJobAttempt(completionEndingEarly(session, "480p", 40));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), "480p", "480p/segment30.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::startSequenceNumber)
        .isEqualTo(30);
  }

  @Test
  @DisplayName(
      "Should start another variant on demand at the last segment with source media when its first"
          + " request lies past the source's reported end")
  void shouldStartAnotherVariantOnDemandAtTheLastSegmentWithSourceMediaWhenRequestedPastTheEnd() {
    var session = startedLadderSession();
    lifecycle.settleCompletedJobAttempt(completionEndingEarly(session, "480p", 40));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(session.getRegistration(), "720p", "720p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(started -> {
          assertThat(started.variantLabel()).isEqualTo("720p");
          assertThat(started.startSequenceNumber()).isEqualTo(40);
        });
  }

  // Segments 40 to 99 are stored, so a replacement that starts at segment 40 makes progress only
  // when it stores segment 100.
  @Test
  @DisplayName(
      "Should exhaust recovery when replacements at the last segment with source media store"
          + " nothing past the segments already stored")
  void shouldExhaustRecoveryWhenReplacementsAtTheLastSegmentWithSourceMediaStoreNothingNew() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    lifecycle.settleCompletedJobAttempt(
        completionEndingEarly(session, StreamSession.defaultVariant(), 40));
    recoverAt(sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    for (var index = 40; index < 100; index++) {
      segmentStore.addSegment(reg(sessionId), SegmentNames.mediaSegmentName(index), new byte[] {1});
    }

    var request =
        earliestArrivingSegmentRequestBuilder()
            .registration(reg(sessionId))
            .segmentName("segment100.m4s")
            .build();
    recover(request);
    clock.advance(Duration.ofSeconds(16));
    recover(request);
    clock.advance(Duration.ofSeconds(60));

    assertThat(recover(request)).isEqualTo(RecoveryResult.EXHAUSTED);
    assertThat(transcodeExecutor.getStartedRequests().getLast().startSequenceNumber())
        .isEqualTo(40);
  }

  private static CompletedJobAttempt completionEndingEarly(
      StreamSession session, String variantLabel, int lastSegmentWithSourceMedia) {
    return CompletedJobAttempt.builder()
        .registration(session.getRegistration())
        .jobAttemptId(session.getVariantHandle(variantLabel).orElseThrow().attemptId())
        .variantLabel(variantLabel)
        .sourceEndedEarly(Optional.of(new SourceEndedEarly(lastSegmentWithSourceMedia, List.of())))
        .build();
  }

  @Test
  @DisplayName(
      "Should start nothing on demand when the requested media segment lies past the advertised timeline")
  void shouldStartNothingOnDemandWhenTheRequestedMediaSegmentLiesPastTheAdvertisedTimeline() {
    var session =
        defaultLadderSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofSeconds(60)).build())
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(session.getRegistration(), "720p", "720p/segment10.m4s");

    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.getVariantHandle("720p")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should stop no video variant when a media segment of a variant that the player has since left is delivered")
  void shouldStopNoVideoVariantWhenAMediaSegmentOfAVariantThatThePlayerHasSinceLeftIsDelivered() {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var played = lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/segment1.m4s");

    lifecycle.completeVariantSwitch(played);

    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // 360p started for an initialization request, its hardware encoder failed while the player
  // requested 480p, and the player's media-segment request of 480p then removed its job attempt.
  @Test
  @DisplayName(
      "Should start no variant for a served playlist when every listed variant's hardware encoder"
          + " failed")
  void shouldStartNoVariantForAServedPlaylistWhenEveryListedVariantsHardwareEncoderFailed() {
    var session = startedLadderSession();
    var registration = session.getRegistration();
    lifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "360p");
    lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");

    var started = lifecycle.startTopListedVariantUnlessOneRuns(session, List.of("360p"));

    assertThat(started).isFalse();
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "360p");
  }

  // 720p started for an initialization request, its hardware encoder failed while the player
  // requested 480p, and the player's media-segment request of 480p then removed its job attempt.
  @Test
  @DisplayName(
      "Should start the next listed variant for a served playlist when the top listed variant's"
          + " hardware encoder failed")
  void shouldStartTheNextListedVariantForAServedPlaylistWhenTheTopListedVariantsEncoderFailed() {
    var session = startedLadderSession();
    var registration = session.getRegistration();
    lifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "720p");
    lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");

    var started = lifecycle.startTopListedVariantUnlessOneRuns(session, List.of("720p", "360p"));

    assertThat(started).isTrue();
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "720p", "360p");
  }

  // The produced range describes the requested variant, so subscribers learn of a switch even when
  // the new variant's media segments are already stored and no producer starts.
  @Test
  @DisplayName(
      "Should announce a change of the requested variant when a media-segment request names another"
          + " variant than the newest request")
  void shouldAnnounceAChangeOfTheRequestedVariantWhenAMediaSegmentRequestNamesAnotherVariant() {
    var sessionId = startedLadderSession().getStreamSessionId();

    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/segment1.m4s");

    var changed = new RequestedVariantChangedEvent(reg(sessionId));
    assertThat(events.getEventsOfType(RequestedVariantChangedEvent.class))
        .containsExactly(changed, changed);
  }

  @Test
  @DisplayName(
      "Should announce no change of the requested variant when a request keeps the variant or asks"
          + " for another variant's initialization segment")
  void shouldAnnounceNoChangeOfTheRequestedVariantWhenARequestKeepsItOrAsksForAnInitSegment() {
    var sessionId = startedLadderSession().getStreamSessionId();
    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    events.clear();

    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment1.m4s");
    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/init.mp4");

    assertThat(events.getEventsOfType(RequestedVariantChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should stop only the stream session's own variant that the player leaves when no worker job slot is free for the switched variant")
  void
      shouldStopOnlyTheStreamSessionsOwnVariantThatThePlayerLeavesWhenNoWorkerJobSlotIsFreeForTheSwitchedVariant() {
    transcodeExecutor.limitJobSlots(3);
    var others = List.of(startedLadderSession(), startedLadderSession());
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var played = lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);

    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/init.mp4");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/segment1.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(others)
        .hasSize(2)
        .allSatisfy(other -> assertThat(other.getVariantHandles()).containsOnlyKeys("480p"));
  }

  @Test
  @DisplayName(
      "Should keep the stream session's own left variant when the worker that it runs on cannot run the switched variant's pinned encoder")
  void
      shouldKeepTheStreamSessionsOwnLeftVariantWhenTheWorkerThatItRunsOnCannotRunTheSwitchedVariantsPinnedEncoder() {
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER, NVENC_WORKER));
    transcodeExecutor.limitJobSlots(LIBX264_WORKER, 1);
    transcodeExecutor.limitJobSlots(NVENC_WORKER, 1);
    var session =
        defaultLadderSessionBuilder()
            .variantEncoders(
                Map.of(
                    "480p",
                    new VariantEncoder(libx264(), EncoderPreset.FASTER),
                    "1080p",
                    new VariantEncoder(h264Nvenc(), EncoderPreset.FASTER)))
            .build();
    var sessionId = session.getStreamSessionId();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var played = lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    var switchedUp =
        lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/segment1.m4s");
    lifecycle.completeVariantSwitch(switchedUp);
    startedLadderSession();

    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment2.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(reg(sessionId), "1080p"))
        .contains(NVENC_WORKER);
  }

  private ProducerLifecycleService lifecycleWith(
      MutexFactory<StreamSessionRegistration> sessionMutex) {
    return StreamingRigFixture.streamingRigBuilder()
        .transcodeExecutor(transcodeExecutor)
        .segmentStore(segmentStore)
        .properties(
            StreamingProperties.builder()
                .targetSegmentDuration(Duration.ofSeconds(6))
                .sessionTimeout(Duration.ofSeconds(60))
                .build())
        .clock(clock)
        .runtimeRegistry(runtimeRegistry)
        .eventPublisher(events)
        .sessionMutex(sessionMutex)
        .build()
        .lifecycle();
  }

  // Plays 480p, then requests 1080p, so the stream session keeps 480p as its left variant beside
  // the running 1080p.
  private StreamSession switchingLadderSession(ProducerLifecycleService lifecycle) {
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var played = lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/segment1.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    return session;
  }

  @Test
  @DisplayName(
      "Should stop each one's left variant without a deadlock when two stream sessions that keep a left variant look for room in each other at once")
  void
      shouldStopEachOnesLeftVariantWithoutADeadlockWhenTwoStreamSessionsThatKeepALeftVariantLookForRoomInEachOtherAtOnce()
          throws Exception {
    var sessionMutex = new ParkingMutexFactory(2);
    var parkingLifecycle = lifecycleWith(sessionMutex);
    transcodeExecutor.limitJobSlots(4);
    var first = switchingLadderSession(parkingLifecycle);
    var second = switchingLadderSession(parkingLifecycle);
    var stoppedBefore = transcodeExecutor.getStoppedVariants().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var firstLooks =
          executor.submit(() ->
              sessionMutex.parkAfterTakingAnotherMutex(() ->
                  parkingLifecycle.stopLeftVariantOfAnotherStreamSession(
                      first.getStreamSessionId(), first.getTranscodeDecision())));
      var secondLooks =
          executor.submit(() ->
              sessionMutex.parkAfterTakingAnotherMutex(() ->
                  parkingLifecycle.stopLeftVariantOfAnotherStreamSession(
                      second.getStreamSessionId(), second.getTranscodeDecision())));
      sessionMutex.awaitParked();
      sessionMutex.release();

      firstLooks.get(2, TimeUnit.SECONDS);
      secondLooks.get(2, TimeUnit.SECONDS);
    }

    var stopped = transcodeExecutor.getStoppedVariants();
    assertThat(stopped.subList(stoppedBefore, stopped.size()))
        .containsExactlyInAnyOrder(
            first.getStreamSessionId() + "/480p", second.getStreamSessionId() + "/480p");
    assertThat(first.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(second.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to start the first-listed variant when no worker job slot is free")
  void
      shouldStopAnotherStreamSessionsLeftVariantToStartTheFirstListedVariantWhenNoWorkerJobSlotIsFree() {
    var switching = switchingLadderSession(lifecycle);
    transcodeExecutor.limitJobSlots(2);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);

    lifecycle.startListedVariant(session, firstListedVariant(session));

    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "480p")).isTrue();
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @ParameterizedTest
  @CsvSource({"2, 0", "1, 1"})
  @DisplayName(
      "Should protect a switch from an older seek when it starts immediately or after local reclaim")
  void shouldProtectASwitchFromAnOlderSeekWhenItStartsImmediatelyOrAfterLocalReclaim(
      int slots, int refusals) {
    var session = startedLadderSession();
    var id = session.getStreamSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment0.m4s"));
    transcodeExecutor.limitJobSlots(slots);

    lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s");

    assertThat(transcodeExecutor.jobSlotRefusals()).isEqualTo(refusals);
    assertSwitchPositionProtected(session);
  }

  @Test
  @DisplayName("Should reclaim from the newly eligible worker when workers change during dispatch")
  void shouldReclaimFromTheNewlyEligibleWorkerWhenWorkersChangeDuringDispatch() {
    var reclaim = switchAfterWorkersChangeDuringDispatch();

    assertThat(reclaim.donor().getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(
            transcodeExecutor.runningExecutionTarget(reclaim.session().getRegistration(), "1080p"))
        .contains(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName("Should protect the retried switch's position when workers change during dispatch")
  void shouldProtectTheRetriedSwitchsPositionWhenWorkersChangeDuringDispatch() {
    var reclaim = switchAfterWorkersChangeDuringDispatch();

    assertSwitchPositionProtected(reclaim.session());
  }

  private record DonorAndSession(StreamSession donor, StreamSession session) {}

  // The first dispatch finds only a departed worker, and its refusal makes the local worker
  // eligible, so the retried switch reclaims a slot from the other session on that worker.
  private DonorAndSession switchAfterWorkersChangeDuringDispatch() {
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TranscodeHandle start(TranscodeRequest request) {
            try {
              return super.start(request);
            } catch (TranscodeException e) {
              setExecutionTargets(List.of(ExecutionTargetId.LOCAL));
              throw e;
            }
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);
    transcodeExecutor.setExecutionTargets(List.of(DEPARTED_WORKER));
    transcodeExecutor.limitJobSlots(2);

    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment1.m4s");
    return new DonorAndSession(donor, session);
  }

  private void assertSwitchPositionProtected(StreamSession session) {
    var older =
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .variantLabel("1080p")
            .segmentName("1080p/segment0.m4s")
            .build();
    assertThat(recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);
    var handle = session.getVariantHandle("1080p").orElseThrow();
    assertThat(handle.startSequenceNumber()).isOne();
    assertThat(handle.attemptId())
        .isEqualTo(transcodeExecutor.getStartedRequests().getLast().attemptId());
  }

  @Test
  @DisplayName(
      "Should keep the other session's left variant when capacity disappears during dispatch")
  void shouldKeepTheOtherSessionsLeftVariantWhenCapacityDisappearsDuringDispatch() {
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TranscodeHandle start(TranscodeRequest request) {
            if (request.startSequenceNumber() == 100) {
              limitJobSlots(2);
            }

            return super.start(request);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);

    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment100.m4s");

    assertThat(donor.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    assertThat(session.getVariantHandles()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave a newer request in control when it arrives during another session's reclaim")
  void shouldLeaveANewerRequestInControlWhenItArrivesDuringAnotherSessionsReclaim()
      throws Exception {
    var mutexes = new ParkingMutexFactory(1);
    lifecycle = lifecycleWith(mutexes);
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);
    var id = session.getStreamSessionId();
    segmentStore.addSegment(reg(id), "480p/segment2.m4s", new byte[] {2});
    transcodeExecutor.limitJobSlots(2);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var older =
          executor.submit(() ->
              mutexes.parkAfterTakingAnotherMutex(
                  () -> lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s")));
      try {
        mutexes.awaitParked();
        executor
            .submit(() -> lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment2.m4s"))
            .get(2, TimeUnit.SECONDS);
      } finally {
        mutexes.release();
      }

      older.get(2, TimeUnit.SECONDS);
    }

    assertThat(donor.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(session.getVariantHandles()).isEmpty();
    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
  }

  @Test
  @DisplayName("Should stop retrying when another session's reclaimed slot is still unavailable")
  void shouldStopRetryingWhenAnotherSessionsReclaimedSlotIsStillUnavailable() {
    lifecycle = lifecycleWith(new MutexFactory<>());
    var donors = List.of(switchingLadderSession(lifecycle), switchingLadderSession(lifecycle));
    var session = defaultLadderSessionBuilder().build();
    lifecycle.register(session);
    transcodeExecutor.limitJobSlots(0);

    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment1.m4s");

    assertThat(session.getVariantHandles()).isEmpty();
    assertThat(transcodeExecutor.jobSlotRefusals()).isEqualTo(2);
    assertThat(donors).filteredOn(donor -> donor.getVariantHandle("480p").isPresent()).hasSize(1);
  }

  @Test
  @DisplayName("Should use current workers for reclaim and retry when a replacement target leaves")
  void shouldUseCurrentWorkersForReclaimAndRetryWhenAReplacementTargetLeaves() {
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
            if (target.equals(DEPARTED_WORKER)) {
              setExecutionTargets(List.of(ExecutionTargetId.LOCAL));
              return new TargetedStart.Refused(StartRefusal.INCOMPATIBLE);
            }

            return super.start(request, target);
          }

          @Override
          public void stopVariant(
              StreamSessionRegistration registration, String label, UUID attemptId) {
            super.stopVariant(registration, label, attemptId);
            setExecutionTargets(List.of(LIBX264_WORKER, ExecutionTargetId.LOCAL));
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    var switching = switchingLadderSession(lifecycle);
    var recovering = startedLadderSession().getStreamSessionId();
    var request = lifecycle.prepareRequestedVariant(reg(recovering), "480p", "480p/segment1.m4s");
    transcodeExecutor.markDead(recovering, "480p");
    transcodeExecutor.limitJobSlots(2);
    transcodeExecutor.setExecutionTargets(List.of(DEPARTED_WORKER));

    recover(request);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(reg(recovering), "480p"))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should reclaim at most one other session's left variant when the replacement still finds no worker slot")
  void shouldReclaimAtMostOneOtherSessionsLeftVariantWhenTheReplacementStillFindsNoWorkerSlot() {
    lifecycle = lifecycleWith(new MutexFactory<>());
    var firstSwitch = switchingLadderSession(lifecycle);
    var secondSwitch = switchingLadderSession(lifecycle);
    var recovering = startedLadderSession().getStreamSessionId();
    var request = lifecycle.prepareRequestedVariant(reg(recovering), "480p", "480p/segment1.m4s");
    transcodeExecutor.markDead(recovering, "480p");
    transcodeExecutor.limitJobSlots(0);

    assertThat(recover(request)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(
            List.of(firstSwitch, secondSwitch).stream()
                .filter(session -> session.getVariantHandle("480p").isPresent()))
        .hasSize(1);
  }

  @Test
  @DisplayName(
      "Should refuse to look for another stream session's left variant when the caller holds a stream session mutex")
  void
      shouldRefuseToLookForAnotherStreamSessionsLeftVariantWhenTheCallerHoldsAStreamSessionMutex() {
    lifecycle = lifecycleWith(new MutexFactory<>());
    var switching = switchingLadderSession(lifecycle);
    var caller = startedLadderSession();
    var registration = caller.getRegistration();
    var callerId = caller.getStreamSessionId();
    var decision = caller.getTranscodeDecision();
    events.whilePublishing(
        _ -> lifecycle.stopLeftVariantOfAnotherStreamSession(callerId, decision));

    assertThatThrownBy(
            () -> lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/segment1.m4s"))
        .isInstanceOf(PlaybackLockOrderException.class);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // The listener runs after the server has noted the newly requested variant and before it starts
  // that variant's job attempt, so the refusal leaves the action half done.
  @Test
  @DisplayName(
      "Should refuse a second stream session's mutex when an event listener asks for it under the first one's mutex")
  void shouldRefuseASecondStreamSessionsMutexWhenAnEventListenerAsksForItUnderTheFirstOnesMutex() {
    lifecycle = lifecycleWith(new MutexFactory<>());
    var session = startedLadderSession();
    var registration = session.getRegistration();
    var other = startedLadderSession().getRegistration();
    events.whilePublishing(_ -> lifecycle.timeUntilStall(other, "480p"));

    assertThatThrownBy(
            () -> lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/segment1.m4s"))
        .isInstanceOf(PlaybackLockOrderException.class);

    assertThat(lifecycle.isRequestedVariant(registration, "1080p")).isTrue();
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(transcodeExecutor.isRunning(registration, "480p")).isTrue();
    assertThat(transcodeExecutor.isRunning(registration, "1080p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should pass on the refusal when the stop of another stream session's left variant asks for a second mutex")
  void shouldPassOnTheRefusalWhenTheStopOfAnotherStreamSessionsLeftVariantAsksForASecondMutex() {
    transcodeExecutor = new MutexAskingExecutor();
    lifecycle = lifecycleWith(new MutexFactory<>());
    var switching = switchingLadderSession(lifecycle);
    transcodeExecutor.limitJobSlots(2);
    var session = defaultLadderSessionBuilder().build();
    var firstListed = firstListedVariant(session);
    lifecycle.register(session);

    assertThatThrownBy(() -> lifecycle.startListedVariant(session, firstListed))
        .isInstanceOf(PlaybackLockOrderException.class);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should pass on the refusal when the stop of the variant that the player left asks for a second mutex")
  void shouldPassOnTheRefusalWhenTheStopOfTheVariantThatThePlayerLeftAsksForASecondMutex() {
    transcodeExecutor = new MutexAskingExecutor();
    lifecycle = lifecycleWith(new MutexFactory<>());
    var switching = switchingLadderSession(lifecycle);
    var delivered =
        lifecycle.prepareRequestedVariant(
            switching.getRegistration(), "1080p", "1080p/segment1.m4s");

    assertThatThrownBy(() -> lifecycle.completeVariantSwitch(delivered))
        .isInstanceOf(PlaybackLockOrderException.class);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  /** Asks for the mutex of a third stream session whenever it stops a variant. */
  private final class MutexAskingExecutor extends FakeTranscodeExecutor {

    private final StreamSessionRegistration third =
        defaultLadderSessionBuilder().build().getRegistration();

    @Override
    public synchronized void stopVariant(
        StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
      lifecycle.timeUntilStall(third, "480p");
      super.stopVariant(registration, variantLabel, attemptId);
    }
  }

  @Test
  @DisplayName(
      "Should take a stream session's mutex again when an event listener asks for it under the same mutex")
  void shouldTakeAStreamSessionsMutexAgainWhenAnEventListenerAsksForItUnderTheSameMutex() {
    var registration = startedLadderSession().getRegistration();
    var answers = new ArrayDeque<Duration>();
    events.whilePublishing(_ -> answers.add(lifecycle.timeUntilStall(registration, "480p")));

    lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/segment1.m4s");

    assertThat(answers).isNotEmpty().containsOnly(Duration.ofSeconds(16));
    assertThat(transcodeExecutor.isRunning(registration, "1080p")).isTrue();
  }

  /**
   * Parks each registered thread right after it takes a stream session mutex that it tried to take
   * without waiting, until the test releases every parked thread.
   */
  private static final class ParkingMutexFactory extends MutexFactory<StreamSessionRegistration> {

    private final Map<StreamSessionRegistration, ReentrantLock> mutexes = new ConcurrentHashMap<>();
    private final Set<Thread> parkingThreads = ConcurrentHashMap.newKeySet();
    private final CountDownLatch parked;
    private final CountDownLatch released = new CountDownLatch(1);

    private ParkingMutexFactory(int parkedThreads) {
      parked = new CountDownLatch(parkedThreads);
    }

    @Override
    public ReentrantLock getMutex(StreamSessionRegistration registration) {
      return mutexes.computeIfAbsent(registration, _ -> new ParkingLock());
    }

    private Void parkAfterTakingAnotherMutex(Runnable action) {
      parkingThreads.add(Thread.currentThread());
      action.run();
      return null;
    }

    private void awaitParked() throws InterruptedException {
      assertThat(parked.await(5, TimeUnit.SECONDS))
          .as("each thread must take another stream session's mutex")
          .isTrue();
    }

    private void release() {
      released.countDown();
    }

    private final class ParkingLock extends ReentrantLock {

      @Override
      public boolean tryLock() {
        var taken = super.tryLock();
        if (taken && parkingThreads.remove(Thread.currentThread())) {
          parked.countDown();
          awaitRelease();
        }

        return taken;
      }

      private void awaitRelease() {
        try {
          assertThat(released.await(5, TimeUnit.SECONDS))
              .as("the test must release the parked threads")
              .isTrue();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("Interrupted while parked at a stream session mutex", e);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should answer that the session is gone when recovering a variant that the stream session does not offer")
  void shouldAnswerThatTheSessionIsGoneWhenRecoveringAVariantThatTheStreamSessionDoesNotOffer() {
    var session = startedLadderSession();
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result = recoverAt(session.getStreamSessionId(), "2160p", "2160p/segment5.m4s");

    assertThat(result).isEqualTo(RecoveryResult.SESSION_GONE);
    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.isSuspended()).isTrue();
  }

  @Test
  @DisplayName(
      "Should relocate the transcode when the requested segment is behind the encoder start")
  void shouldRelocateTheTranscodeWhenTheRequestedSegmentIsBehindTheEncoderStart() {
    var session = startedSession();
    // Move the encoder forward first: segment50 is far ahead of fresh output.
    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment50.m4s");

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment10.m4s");

    // The encoder started at segment50 and will never produce segment10.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(3);
    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isEqualTo(10);
  }

  @Test
  @DisplayName(
      "Should keep a newer request's position when an older request relocates the variant, so the"
          + " pauser credits no media the viewer passed")
  void shouldKeepANewerRequestsPositionWhenAnOlderRequestRelocatesTheVariant() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    var relocated = startedSession();
    var sessionId = relocated.getStreamSessionId();
    publishDefaultSegments(relocated, 21, 31);
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment20.m4s");
    lifecycle.prepareRequestedVariant(
        reg(sessionId), StreamSession.defaultVariant(), "segment30.m4s");
    recover(older);
    publishDefaultSegments(relocated, 20, 31);
    lifecycle.segmentRequestEnded(older);
    publishDefaultSegments(relocated, 32, 32);
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should count only the job attempts that a yield newly names when a later yield names one"
          + " again")
  void shouldCountOnlyTheJobAttemptsThatAYieldNewlyNamesWhenALaterYieldNamesOneAgain() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    recoverAt(
        startedSession().getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");
    var secondSteady = startedSession();
    publishDefaultSegments(secondSteady, 1, 9);
    lifecycle.prepareRequestedVariant(
        secondSteady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");

    recoverAt(
        startedSession().getStreamSessionId(), StreamSession.defaultVariant(), "segment200.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactlyInAnyOrder(
            steady.getHandle().orElseThrow().attemptId(),
            secondSteady.getHandle().orElseThrow().attemptId());
    assertThat(transcodeExecutor.yields()).hasSize(2);
    assertThat(meters.counter("streamarr.streaming.seek_yielded_job_attempts").count())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should keep the farthest of the newer requests' positions when an older request relocates"
          + " the variant")
  void shouldKeepTheFarthestOfTheNewerRequestsPositionsWhenAnOlderRequestRelocatesTheVariant() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    var relocated = startedSession();
    var sessionId = relocated.getStreamSessionId();
    publishDefaultSegments(relocated, 21, 31);
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment20.m4s");
    lifecycle.prepareRequestedVariant(
        reg(sessionId), StreamSession.defaultVariant(), "segment31.m4s");
    lifecycle.prepareRequestedVariant(
        reg(sessionId), StreamSession.defaultVariant(), "segment25.m4s");
    recover(older);
    publishDefaultSegments(relocated, 20, 31);
    lifecycle.segmentRequestEnded(older);
    publishDefaultSegments(relocated, 32, 32);
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  // The player was at 300 s, segment 50, and seeks back to segment 10. The report has the system's
  // time, so the server's clock goes on from there.
  @Test
  @DisplayName(
      "Should name the job attempt of a player that seeks back when its last timeline report is from"
          + " before that seek")
  void shouldNameTheJobAttemptOfAPlayerThatSeeksBackWhenItsLastReportIsFromBeforeThatSeek() {
    var steady = startedSession();
    recoverAt(steady.getStreamSessionId(), StreamSession.defaultVariant(), "segment50.m4s");
    steady.updatePlaybackState(300, PlaybackState.PAUSED);
    var reportedAt = steady.getLatestTimelineReport().orElseThrow().reportedAt();
    clock.advance(Duration.between(clock.instant(), reportedAt.plusSeconds(1)));
    var seekBack =
        lifecycle.prepareRequestedVariant(
            steady.getRegistration(), StreamSession.defaultVariant(), "segment10.m4s");
    recover(seekBack);
    publishDefaultSegments(steady, 10, 19);
    lifecycle.segmentRequestEnded(seekBack);
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should not credit a job attempt with media when an earlier job attempt's upload stores it"
          + " after the job attempt started")
  void
      shouldNotCreditAJobAttemptWithMediaWhenAnEarlierJobAttemptsUploadStoresItAfterTheJobAttemptStarted() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    var replaced = startedSession();
    var sessionId = replaced.getStreamSessionId();
    var earlierAttempt = replaced.getHandle().orElseThrow().attemptId();
    publishDefaultSegments(replaced, 21, 40);
    var seek =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment20.m4s");
    recover(seek);
    publishDefaultSegments(replaced, 20, 20);
    lifecycle.segmentRequestEnded(seek);
    storeDefaultSegments(replaced, 41, 41);
    publications.onMediaSegmentPublished(published(replaced, earlierAttempt, 41));
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(replaced.getHandle().orElseThrow().attemptId()).isNotEqualTo(earlierAttempt);
    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should keep a restarted stream session's seek pending when a request from before the restart"
          + " for the same segment ends")
  void
      shouldKeepARestartedStreamSessionsSeekPendingWhenARequestFromBeforeTheRestartForTheSameSegmentEnds() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    var ended = startedSession();
    var earlier =
        lifecycle.prepareRequestedVariant(
            ended.getRegistration(), StreamSession.defaultVariant(), "segment100.m4s");
    end(ended);
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
            .build();
    lifecycle.register(restarted);
    lifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    recover(
        lifecycle.prepareRequestedVariant(
            restarted.getRegistration(), StreamSession.defaultVariant(), "segment100.m4s"));

    lifecycle.segmentRequestEnded(earlier);

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should name a restarted stream session's job attempt for a seek when a late upload arrived"
          + " between its end and its restart")
  void
      shouldNameARestartedStreamSessionsJobAttemptForASeekWhenALateUploadArrivedBetweenItsEndAndItsRestart() {
    var ended = startedSession();
    var sessionId = ended.getStreamSessionId();
    var lateUpload = published(ended, ended.getHandle().orElseThrow().attemptId(), 5);
    end(ended);
    publications.onMediaSegmentPublished(lateUpload);
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(sessionId))
            .build();
    lifecycle.register(restarted);
    lifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    publishDefaultSegments(restarted, 1, 9);
    lifecycle.prepareRequestedVariant(
        restarted.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(restarted.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should hold back a restarted stream session's job attempt and name it for a seek when an"
          + " upload from before the restart is announced after it")
  void
      shouldHoldBackARestartedStreamSessionsJobAttemptAndNameItForASeekWhenAnUploadFromBeforeTheRestartIsAnnouncedAfterIt() {
    var ended = startedSession();
    var sessionId = ended.getStreamSessionId();
    var lateUpload = published(ended, ended.getHandle().orElseThrow().attemptId(), 5);
    end(ended);
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(sessionId))
            .build();
    lifecycle.register(restarted);
    publications.onMediaSegmentPublished(lateUpload);
    lifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    lifecycle.prepareRequestedVariant(
        restarted.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    publishDefaultSegments(restarted, 0, 11);
    var seeking = startedSession();

    recoverAt(seeking.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // Segments 1 to 11 hold 66 s, and a hold ends when the viewer is 30 s behind.
    var attemptId = restarted.getHandle().orElseThrow().attemptId();
    assertThat(transcodeExecutor.holdBacks())
        .containsExactly(
            new HeldBack(ExecutionTargetId.LOCAL, Map.of(attemptId, Duration.ofSeconds(36))));
    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds()).containsExactly(attemptId);
  }

  @Test
  @DisplayName(
      "Should keep a restarted stream session's job attempt held back when an upload from before"
          + " the restart is about to take the pause lock while the restart goes on")
  void
      shouldKeepARestartedStreamSessionsJobAttemptHeldBackWhenAnUploadFromBeforeTheRestartIsAboutToTakeThePauseLock()
          throws Exception {
    var ended = startedSession();
    var lateUpload = published(ended, ended.getHandle().orElseThrow().attemptId(), 5);
    var restartIsHeldBack = new CountDownLatch(1);
    meterClock.parkNextReaderUntil(restartIsHeldBack);

    try (var announcement =
        BoundedTask.start(() -> publications.onMediaSegmentPublished(lateUpload))) {
      meterClock.awaitParkedReader();
      var restarted = restartedAheadOfItsViewer(ended);
      restartIsHeldBack.countDown();
      announcement.await(BOUND);

      assertThat(transcodeExecutor.holdBacks())
          .containsExactly(heldBackFor(restarted, Duration.ofSeconds(36)));
    }
  }

  @Test
  @DisplayName(
      "Should send no other hold for a restarted stream session's job attempt when an upload from"
          + " before the restart is announced after the hold ended")
  void
      shouldSendNoOtherHoldForARestartedStreamSessionsJobAttemptWhenAnUploadFromBeforeTheRestartIsAnnouncedAfterTheHoldEnded() {
    var ended = startedSession();
    var lateUpload = published(ended, ended.getHandle().orElseThrow().attemptId(), 5);
    var restarted = restartedAheadOfItsViewer(ended);
    clock.advance(Duration.ofSeconds(37));

    publications.onMediaSegmentPublished(lateUpload);

    assertThat(transcodeExecutor.holdBacks())
        .containsExactly(heldBackFor(restarted, Duration.ofSeconds(36)));
  }

  // The viewer is at segment 0. Segments 1 to 11 hold 66 s, and a hold ends when 30 s are left.
  private StreamSession restartedAheadOfItsViewer(StreamSession session) {
    end(session);
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(session.getStreamSessionId()))
            .build();
    lifecycle.register(restarted);
    lifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    lifecycle.prepareRequestedVariant(
        restarted.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    publishDefaultSegments(restarted, 0, 11);
    return restarted;
  }

  private static HeldBack heldBackFor(StreamSession session, Duration releaseAfter) {
    var attemptId = session.getHandle().orElseThrow().attemptId();
    return new HeldBack(ExecutionTargetId.LOCAL, Map.of(attemptId, releaseAfter));
  }

  /**
   * Parks the next thread that reads a meter's time. A thread that needs the pause lock reads it
   * just before it waits for the lock.
   */
  private static final class ParkingMeterClock implements Clock {

    private final AtomicReference<CountDownLatch> nextReaderWaitsFor = new AtomicReference<>();
    private final CountDownLatch readerParked = new CountDownLatch(1);

    private void parkNextReaderUntil(CountDownLatch latch) {
      nextReaderWaitsFor.set(latch);
    }

    private void awaitParkedReader() throws InterruptedException {
      assertThat(readerParked.await(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("a thread must read the meter's time")
          .isTrue();
    }

    @Override
    public long wallTime() {
      return Clock.SYSTEM.wallTime();
    }

    @Override
    public long monotonicTime() {
      Optional.ofNullable(nextReaderWaitsFor.getAndSet(null)).ifPresent(this::parkUntil);
      return Clock.SYSTEM.monotonicTime();
    }

    private void parkUntil(CountDownLatch latch) {
      readerParked.countDown();
      try {
        latch.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void end(StreamSession session) {
    lifecycle.removeSession(session.getRegistration());
    lifecycle.stopEndedStreamSession(session.getRegistration());
    lifecycle.forgetRecovery(session.getRegistration());
  }

  @Test
  @DisplayName(
      "Should relocate when the segment store lost the media segment that the running job attempt"
          + " stored one relocation gap before the request")
  void
      shouldRelocateWhenTheSegmentStoreLostTheMediaSegmentThatTheRunningJobAttemptStoredOneRelocationGapBeforeTheRequest() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    publishDefaultSegments(session, 96, 97);
    segmentStore.deleteSegmentsOf(session.getRegistration());

    recoverAt(sessionId, StreamSession.defaultVariant(), "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 101);
  }

  @Test
  @DisplayName("Should wait when the requested segment is near the encoder start")
  void shouldWaitWhenTheRequestedSegmentIsNearTheEncoderStart() {
    var session = startedSession();
    var attemptBefore = session.getHandle().orElseThrow().attemptId();
    var requestsBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment2.m4s");

    // The encoder started at segment0 and will reach segment2 shortly.
    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(requestsBefore);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptBefore);
  }

  @Test
  @DisplayName("Should wait when the encoder is within the forward gap of the request")
  void shouldWaitWhenTheEncoderIsWithinTheForwardGapOfTheRequest() {
    var session = startedSession();
    publishDefaultSegments(session, 96, 96);
    var attemptBefore = session.getHandle().orElseThrow().attemptId();
    var requestsBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // The running job attempt stored segment96, so the encoder is close behind the request.
    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(requestsBefore);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptBefore);
  }

  // The job attempt at segment 90 has stored segments 90 to 97, so it stored segment 97 again and
  // is one relocation gap behind the request.
  @Test
  @DisplayName(
      "Should wait when the running job attempt stored again the media segment that an earlier job"
          + " attempt had stored one relocation gap before the request")
  void
      shouldWaitWhenTheRunningJobAttemptStoredAgainTheMediaSegmentThatAnEarlierJobAttemptHadStoredOneRelocationGapBeforeTheRequest() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    recoverAt(sessionId, StreamSession.defaultVariant(), "segment96.m4s");
    publishDefaultSegments(session, 96, 100);
    recoverAt(sessionId, StreamSession.defaultVariant(), "segment90.m4s");
    publishDefaultSegments(session, 90, 97);

    recoverAt(sessionId, StreamSession.defaultVariant(), "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 96, 90);
  }

  @Test
  @DisplayName("Should not relocate when the requested segment already exists")
  void shouldNotRelocateWhenTheRequestedSegmentAlreadyExists() {
    var session = startedSession();
    segmentStore.addSegment(session.getRegistration(), "segment10.m4s", new byte[] {1});
    var attemptBefore = session.getHandle().orElseThrow().attemptId();
    var requestsBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment10.m4s");

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(requestsBefore);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptBefore);
  }

  @Test
  @DisplayName("Should stop producers and mark active handles suspended when suspending")
  void shouldStopProducersAndMarkActiveHandlesSuspendedWhenSuspending() {
    var session = startedSession();

    assertThat(lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX))
        .isTrue();

    assertThat(transcodeExecutor.getStopped()).contains(session.getStreamSessionId());
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  @Test
  @DisplayName("Should keep producers running when the last request arrived at the cutoff")
  void shouldKeepProducersRunningWhenTheLastRequestArrivedAtTheCutoff() {
    var session = startedSession();
    var cutoff = session.getLastAccessedAt();

    assertThat(lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), cutoff)).isFalse();

    assertThat(transcodeExecutor.getStopped()).isEmpty();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName("Should not resurrect an ended stream session when suspending it")
  void shouldNotResurrectEndedStreamSessionWhenSuspending() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    lifecycle.removeSession(session.getRegistration());

    // The reaper iterates a snapshot, so it can still hold a reference to an ended session.
    assertThat(lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX))
        .isFalse();

    assertThat(runtimeRegistry.findById(sessionId)).isEmpty();
  }

  @Test
  @DisplayName("Should preserve the attempt identity when suspending an active handle")
  void shouldPreserveTheAttemptIdentityWhenSuspendingAnActiveHandle() {
    var session = startedSession();
    var attemptId = session.getHandle().orElseThrow().attemptId();

    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptId);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  private RecoveryResult recover(SegmentRequest request) {
    return lifecycle.recoverResolved(request).result();
  }

  private RecoveryResult recover(StreamSession session) {
    return recover(
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .segmentName("segment2.m4s")
            .build());
  }

  private RecoveryResult recoverAt(UUID sessionId, String variantLabel, String segmentName) {
    return recover(
        earliestArrivingSegmentRequestBuilder()
            .registration(reg(sessionId))
            .variantLabel(variantLabel)
            .segmentName(segmentName)
            .build());
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeStatus.class,
      names = {"SUSPENDED", "ACTIVE"})
  @DisplayName("Should leave the stream gone when it is removed during a storage check")
  void shouldLeaveTheStreamGoneWhenItIsRemovedDuringAStorageCheck(TranscodeStatus status) {
    var beforeLookup = beforeStorageCheck();
    var session = midTimelineSession();
    var id = session.getStreamSessionId();
    if (status == TranscodeStatus.SUSPENDED) {
      lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    }

    beforeLookup.add(() -> {
      assertThat(lifecycle.removeSession(session.getRegistration())).containsSame(session);
      lifecycle.stopEndedStreamSession(session.getRegistration());
      lifecycle.forgetRecovery(session.getRegistration());
    });

    assertThat(recover(session)).isEqualTo(RecoveryResult.SESSION_GONE);
    assertThat(runtimeRegistry.findById(id)).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  private ArrayDeque<Runnable> beforeStorageCheck() {
    var beforeLookup = new ArrayDeque<Runnable>();
    segmentStore =
        new FakeSegmentStore() {
          @Override
          public boolean segmentExists(StreamSessionRegistration registration, String name) {
            var change = beforeLookup.poll();
            if (change != null) {
              change.run();
            }

            return super.segmentExists(registration, name);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    return beforeLookup;
  }

  private ArrayDeque<Runnable> onTargetDiscovery() {
    var changes = new ArrayDeque<Runnable>();
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
            var change = changes.poll();
            if (change != null) {
              change.run();
            }

            return super.executionTargets(requirements);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    return changes;
  }

  @Test
  @DisplayName("Should keep the newly requested encode when a switch overtakes target discovery")
  void shouldKeepTheNewlyRequestedEncodeWhenASwitchOvertakesTargetDiscovery() {
    var changes = onTargetDiscovery();
    var id = startedLadderSession().getStreamSessionId();
    var played = lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    recover(played);
    clock.advance(Duration.ofSeconds(16));
    changes.add(() -> {
      lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s");
      transcodeExecutor.limitJobSlots(1);
    });

    assertThat(recover(played)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
    assertThat(transcodeExecutor.isRunning(reg(id), "1080p")).isTrue();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the donor copy when a media request overtakes initialization recovery")
  void shouldKeepTheDonorCopyWhenAMediaRequestOvertakesInitializationRecovery() {
    var changes = onTargetDiscovery();
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 1);
    var donor = copyLadderSessionBuilder().build();
    lifecycle.register(donor);
    lifecycle.startListedVariant(donor, firstListedVariant(donor));
    var donorId = donor.getStreamSessionId();
    var label = StreamSession.defaultVariant();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(reg(donorId), label, "segment0.m4s"));
    lifecycle.prepareRequestedVariant(reg(donorId), "1080p", "1080p/segment1.m4s");
    var session = startedSession();
    var id = session.getStreamSessionId();
    assertThat(
            transcodeExecutor.refusedCopyStart(
                session.getRegistration(), session.getHandle().orElseThrow().attemptId()))
        .contains(ExecutionTargetId.LOCAL);
    var init = lifecycle.prepareRequestedVariant(reg(id), label, "init.mp4");
    changes.add(() -> lifecycle.prepareRequestedVariant(reg(id), label, "segment0.m4s"));

    assertThat(recover(init)).isEqualTo(RecoveryResult.WAITING);
    assertThat(donor.getVariantHandles()).containsOnlyKeys(label, "1080p");
    assertThat(transcodeExecutor.isRunning(reg(donorId), label)).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left copy only for a video request when a copy was"
          + " refused before the player requested media")
  void shouldStopAnotherSessionsLeftCopyOnlyForAVideoRequestWhenACopyWasRefusedBeforeMedia() {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var donor = defaultLadderSessionBuilder().transcodeDecision(remuxDecision()).build();
    lifecycle.register(donor);
    lifecycle.startListedVariant(donor, firstListedVariant(donor));
    var donorRegistration = donor.getRegistration();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(donorRegistration, "480p", "480p/segment0.m4s"));
    lifecycle.prepareRequestedVariant(donorRegistration, "1080p", "1080p/segment1.m4s");
    var refused = startedSession().getRegistration();
    var init =
        earliestArrivingSegmentRequestBuilder()
            .registration(refused)
            .variantLabel(StreamSession.defaultVariant())
            .segmentName("init.mp4");

    recover(init.audioRenditionStreamIndex(OptionalInt.of(1)).build());

    assertThat(transcodeExecutor.isRunning(donorRegistration, "480p")).isTrue();

    recover(init.audioRenditionStreamIndex(OptionalInt.empty()).build());

    assertThat(transcodeExecutor.isRunning(donorRegistration, "480p")).isFalse();
    assertThat(transcodeExecutor.isRunning(refused, StreamSession.defaultVariant())).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when a worker refuses at its maximum a"
          + " variant that the server did not start before the player requested media")
  void shouldKeepAnotherSessionsLeftVariantWhenAWorkerRefusesAVariantThatTheServerDidNotStart() {
    var donor = startedLadderSession().getRegistration();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(donor, "480p", "480p/segment0.m4s"));
    lifecycle.prepareRequestedVariant(donor, "1080p", "1080p/segment1.m4s");
    var session = startedLadderSession();
    var registration = session.getRegistration();
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 3);

    recover(lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/init.mp4"));

    assertThat(transcodeExecutor.isRunning(registration, "1080p")).isFalse();
    assertThat(transcodeExecutor.isRunning(donor, "480p")).isTrue();
  }

  private Duration timeUntilStall(StreamSession session) {
    return lifecycle.timeUntilStall(session.getRegistration(), StreamSession.defaultVariant());
  }

  @Test
  @DisplayName("Should use copy timing when only audio is encoded")
  void shouldUseCopyTimingWhenOnlyAudioIsEncoded() {
    var session = startedAudioOnlyEncode();
    storeDefaultSegments(session, 0, 1);
    var seek =
        lifecycle.prepareRequestedVariant(
            session.getRegistration(), StreamSession.defaultVariant(), "segment20.m4s");

    recover(seek);

    assertThat(session.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(20);
    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(16));
  }

  @Test
  @DisplayName("Should settle the running attempt's short copy once when only audio is encoded")
  void shouldSettleTheRunningAttemptsShortCopyOnceWhenOnlyAudioIsEncoded() {
    var session = startedAudioOnlyEncode();
    var label = StreamSession.defaultVariant();
    var replaced = completionEndingEarly(session, label, 30);
    recoverAt(session.getStreamSessionId(), label, "segment20.m4s");
    storeDefaultSegments(session, 20, 21);
    var current = completionEndingEarly(session, label, 21);

    assertThat(lifecycle.settleCompletedJobAttempt(replaced)).isEmpty();
    assertThat(lifecycle.settleCompletedJobAttempt(current).orElseThrow().lastMediaSegmentIndex())
        .isEqualTo(21);
    assertThat(lifecycle.settleCompletedJobAttempt(current)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should record the source end when a replaced attempt completes while only audio is encoded")
  void shouldRecordTheSourceEndWhenAReplacedAttemptCompletesWhileOnlyAudioIsEncoded() {
    var session = startedAudioOnlyEncode();
    var replaced = completionEndingEarly(session, StreamSession.defaultVariant(), 30);
    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment20.m4s");
    assertThat(session.getHandle().orElseThrow().attemptId()).isNotEqualTo(replaced.jobAttemptId());

    lifecycle.settleCompletedJobAttempt(replaced);

    assertThat(session.getLastSegmentWithSourceMedia()).hasValue(30);
  }

  private StreamSession startedAudioOnlyEncode() {
    var decision =
        remuxDecision().toBuilder()
            .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
            .audioDecision(AudioDecision.stereoAac())
            .build();
    var session = defaultSessionBuilder().transcodeDecision(decision).build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  @Test
  @DisplayName(
      "Should retain the worker budget when a replacement attempt reports progress without storing video")
  void shouldRetainTheWorkerBudgetWhenAReplacementAttemptReportsProgressWithoutStoringVideo() {
    var session = startedSession();
    var first = session.getHandle().orElseThrow();
    transcodeExecutor.markDead(session.getStreamSessionId());
    recover(session);
    var attempt = session.getHandle().orElseThrow();
    assertThat(attempt.attemptId()).isNotEqualTo(first.attemptId());

    var listener = new JobAttemptProgressListener(lifecycle);
    clock.advance(Duration.ofSeconds(12));
    listener.onJobAttemptProgressed(progressOf(session, attempt.attemptId()));
    clock.advance(Duration.ofSeconds(9));
    listener.onJobAttemptProgressed(progressOf(session, first.attemptId()));

    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(1));
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);
    clock.advance(Duration.ofSeconds(1));
    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should discard the earlier registration's switch and progress when a cleaned-up stream"
          + " session ID is reused")
  void
      shouldDiscardTheEarlierRegistrationsSwitchAndProgressWhenACleanedUpStreamSessionIdIsReused() {
    var reuse = reuseAfterCleanup();

    lifecycle.restartStallClock(
        reuse.earlierRequest().registration(), "480p", reuse.earlierAttempt());

    assertThat(lifecycle.timeUntilStall(reuse.next().getRegistration(), "480p"))
        .isEqualTo(Duration.ofSeconds(16));
    assertThat(lifecycle.isRequestedVariant(reuse.next().getRegistration(), "1080p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should number requests after the earlier registration's when a cleaned-up stream session ID"
          + " is reused")
  void shouldNumberRequestsAfterTheEarlierRegistrationsWhenACleanedUpStreamSessionIdIsReused() {
    var reuse = reuseAfterCleanup();

    var fresh =
        lifecycle.prepareRequestedVariant(
            reuse.next().getRegistration(), "480p", "480p/segment1.m4s");

    assertThat(fresh.arrival()).isGreaterThan(reuse.earlierRequest().arrival());
  }

  @Test
  @DisplayName(
      "Should ignore the earlier registration's delivery when a cleaned-up stream session ID is"
          + " reused")
  void shouldIgnoreTheEarlierRegistrationsDeliveryWhenACleanedUpStreamSessionIdIsReused() {
    var reuse = reuseAfterCleanup();
    var next = reuse.next();
    var registration = next.getRegistration();
    var fresh = lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment1.m4s");
    lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/init.mp4");

    lifecycle.completeVariantSwitch(reuse.earlierRequest());

    assertThat(next.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    lifecycle.completeVariantSwitch(fresh);
    assertThat(next.getVariantHandles()).containsOnlyKeys("480p");
  }

  // The reaper found the ended start idle, and the stream session started again before it acted.
  @Test
  @DisplayName("Should keep the restart's job running when the ended start is suspended after it")
  void shouldKeepTheRestartsJobRunningWhenTheEndedStartIsSuspendedAfterIt() {
    var reuse = reuseAfterCleanup();
    var ended = reuse.earlierRequest().registration();

    assertThat(lifecycle.suspendIfLastAccessedBefore(ended, Instant.MAX)).isFalse();

    assertThat(reuse.next().getVariantHandles().values())
        .extracting(TranscodeHandle::status)
        .contains(TranscodeStatus.ACTIVE);
  }

  private record ReusedStreamSessionId(
      StreamSession next, SegmentRequest earlierRequest, UUID earlierAttempt) {}

  // The earlier registration switched to 480p, then delivery cleanup ran before the ID returned.
  private ReusedStreamSessionId reuseAfterCleanup() {
    var first = startedLadderSession();
    var id = first.getStreamSessionId();
    var earlier = lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment0.m4s");
    recover(earlier);
    var attempt = first.getVariantHandle("480p").orElseThrow().attemptId();
    assertThat(lifecycle.removeSession(first.getRegistration())).containsSame(first);
    lifecycle.stopEndedStreamSession(first.getRegistration());
    lifecycle.forgetRecovery(first.getRegistration());
    clock.advance(Duration.ofMinutes(1));
    var next =
        defaultLadderSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(id))
            .build();
    lifecycle.register(next);
    lifecycle.startListedVariant(next, firstListedVariant(next));
    return new ReusedStreamSessionId(next, earlier, attempt);
  }

  @Test
  @DisplayName(
      "Should bound a held request's wait by the startup stall threshold when recovery tracks no job attempt of the variant")
  void shouldBoundHeldRequestsWaitByStartupStallThresholdWhenRecoveryTracksNoJobAttempt() {
    var session = startedSession();

    // The default 10 s stall threshold plus the 6 s target segment duration.
    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(16));
  }

  @ParameterizedTest(name = "{0} at segment {1}")
  @CsvSource({"480p, 2, 16", "480p, 20, 22", "default, 20, 16"})
  @DisplayName(
      "Should give one target segment duration for each segment a job attempt encodes before its first stored segment when it has stored nothing yet")
  void
      shouldGiveOneTargetSegmentDurationForEachSegmentBeforeTheFirstStoredWhenAJobAttemptHasStoredNothingYet(
          String variantLabel, int segmentIndex, long expectedSeconds) {
    var session = variantLabel.equals("480p") ? startedLadderSession() : startedSession();
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);
    if (!variantLabel.equals(StreamSession.defaultVariant())) {
      segmentName = variantLabel + "/" + segmentName;
    }

    recover(
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .variantLabel(variantLabel)
            .segmentName(segmentName)
            .build());

    // The default 10 s stall threshold, plus 6 s for the first segment, plus 6 s for the preroll
    // segment that an encoded job attempt starting after segment 0 encodes before it.
    assertThat(lifecycle.timeUntilStall(session.getRegistration(), variantLabel))
        .isEqualTo(Duration.ofSeconds(expectedSeconds));
  }

  @Test
  @DisplayName("Should leave six seconds when four seconds have passed since the upload")
  void shouldLeaveSixSecondsWhenFourSecondsHavePassedSinceTheUpload() {
    var session = startedSession();
    publishDefaultSegments(session, 0, 0);
    recover(session);

    clock.advance(Duration.ofSeconds(4));

    // The upload of segment 0 took the attempt out of startup, so the 10 s stall threshold applies.
    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(6));
  }

  // ADR 0037: each progress report that advances the output restarts the stall clock, so a long
  // merged segment keeps its producer while FFmpeg's output advances.
  @Test
  @DisplayName("Should push back the stall deadline when the tracked job attempt reports progress")
  void shouldPushBackTheStallDeadlineWhenTheTrackedJobAttemptReportsProgress() {
    var session = startedSession();
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    recover(session);
    clock.advance(Duration.ofSeconds(8));

    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(progressOf(session, session.getHandle().orElseThrow().attemptId()));
    clock.advance(Duration.ofSeconds(8));

    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(2));
  }

  // The startup allowance covers the first merged segment's whole span. Once the attempt reports
  // progress it has started, so silence after that is measured against the stall threshold.
  @Test
  @DisplayName(
      "Should use the stall threshold when the job attempt reports progress before its first"
          + " segment")
  void shouldUseTheStallThresholdWhenTheJobAttemptReportsProgressBeforeItsFirstSegment() {
    var session = startedSession();
    recover(session);
    clock.advance(Duration.ofSeconds(3));

    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(progressOf(session, session.getHandle().orElseThrow().attemptId()));
    clock.advance(Duration.ofSeconds(4));

    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(6));
  }

  @Test
  @DisplayName(
      "Should use the stall threshold when the running job attempt reports progress before any"
          + " recovery pass")
  void shouldUseTheStallThresholdWhenTheRunningJobAttemptReportsProgressBeforeAnyRecoveryPass() {
    var session = startedSession();

    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(progressOf(session, session.getHandle().orElseThrow().attemptId()));
    clock.advance(Duration.ofSeconds(4));
    recover(session);

    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(6));
  }

  @Test
  @DisplayName(
      "Should keep the stall deadline when progress names a job attempt that recovery does not"
          + " track")
  void shouldKeepTheStallDeadlineWhenProgressNamesAJobAttemptThatRecoveryDoesNotTrack() {
    var session = startedSession();
    segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    recover(session);
    clock.advance(Duration.ofSeconds(8));

    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(progressOf(session, UUID.randomUUID()));
    clock.advance(Duration.ofSeconds(8));

    assertThat(timeUntilStall(session)).isZero();
  }

  private static JobAttemptProgressedEvent progressOf(StreamSession session, UUID jobAttemptId) {
    return JobAttemptProgressedEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(jobAttemptId)
        .variantLabel(StreamSession.defaultVariant())
        .build();
  }

  @Test
  @DisplayName(
      "Should end a held request's wait at once when the tracked job attempt is past its stall deadline")
  void shouldEndHeldRequestsWaitAtOnceWhenTrackedJobAttemptIsPastItsStallDeadline() {
    var session = startedSession();
    recover(session);

    clock.advance(Duration.ofSeconds(20));

    assertThat(timeUntilStall(session)).isZero();
  }

  @Test
  @DisplayName(
      "Should install a fresh attempt at the requested offset when recovering a dead producer")
  void shouldInstallFreshAttemptAtRequestedOffsetWhenRecoveringDeadProducer() {
    var session = startedSession();
    var deadAttempt = session.getHandle().orElseThrow().attemptId();
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    var handle = session.getHandle().orElseThrow();
    assertThat(handle.status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(handle.attemptId()).isNotEqualTo(deadAttempt);
    assertThat(handle.startSequenceNumber()).isEqualTo(2);
    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.attemptId()).isEqualTo(handle.attemptId());
  }

  @Test
  @DisplayName(
      "Should advertise the whole timeline's media segment count when installing a replacement attempt")
  void shouldAdvertiseTheWholeTimelineMediaSegmentCountWhenInstallingReplacementAttempt() {
    var sixtySecondSession = sessionWithDurationBuilder(60).build();
    lifecycle.register(sixtySecondSession);
    lifecycle.startListedVariant(sixtySecondSession, firstListedVariant(sixtySecondSession));
    transcodeExecutor.markDead(sixtySecondSession.getStreamSessionId());

    recover(sixtySecondSession);

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.mediaSegmentCount()).isEqualTo(10);
  }

  // 1,439 frames at 23.976 fps end the video at 60.018 s, so no frame starts after 60 s.
  @Test
  @DisplayName(
      "Should start no job attempt in the final slot when an encode's media ends less than 2 s into"
          + " it, and list each segment's start in the job instead")
  void shouldStartNoJobAttemptInTheFinalSlotWhenAnEncodesMediaEndsLessThan2sIntoIt() {
    var session =
        defaultSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofMillis(60_018)).build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var first = transcodeExecutor.getStartedRequests().getFirst();

    var result =
        recover(
            earliestArrivingSegmentRequestBuilder()
                .registration(session.getRegistration())
                .segmentName("segment10.m4s")
                .build());

    assertThat(first.mediaSegmentCount()).isEqualTo(10);
    assertThat(first.exactSegmentStarts())
        .hasValue(
            new ExactSegmentStarts(
                List.of(0L, 6L, 12L, 18L, 24L, 30L, 36L, 42L, 48L, 54L), new Fraction(1, 1)));
    assertThat(result).isEqualTo(RecoveryResult.SEGMENT_NOT_ADVERTISED);
    assertThat(transcodeExecutor.getStartedRequests()).containsExactly(first);
  }

  // Segment 7 starts at 42 s. The worker finds the last keyframe that presents at or before 41.5 s
  // in the source, also when the video ends before that time, so the video's probed end changes
  // nothing that the server sends.
  @ParameterizedTest(name = "video ends at {0} s")
  @ValueSource(ints = {3, 12, 36, 37, 48})
  @DisplayName(
      "Should send the time 0.5 s before the first segment, and no seek position, when an encode"
          + " reads a source whose keyframes are not known, wherever its video ends")
  void shouldSendTheTimeHalfASecondBeforeTheFirstSegmentWhenAnEncodeReadsUnknownKeyframes(
      int videoEndSeconds) {
    var probe =
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(48))
            .keyframes(new KeyframeKnowledge.NotReported())
            .build();
    var session =
        defaultSessionBuilder()
            .mediaProbe(
                probe.toBuilder()
                    .streams(
                        List.of(
                            ProbeFixture.videoStreamBuilder(probe)
                                .endTime(Optional.of(Duration.ofSeconds(videoEndSeconds)))
                                .build()))
                    .build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    transcodeExecutor.markDead(session.getStreamSessionId());

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment7.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(7);
    assertThat(request.keyframeSeekPosition()).isEmpty();
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .hasValue(Duration.ofMillis(41_500));
  }

  @Test
  @DisplayName(
      "Should carry the last advertised segment's end in every job attempt when a dead producer is replaced")
  void shouldCarryTheLastAdvertisedSegmentsEndInEveryJobAttemptWhenADeadProducerIsReplaced() {
    var session =
        defaultSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofMillis(60_018)).build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    transcodeExecutor.markDead(session.getStreamSessionId());

    recover(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .hasSize(2)
        .extracting(TranscodeRequest::advertisedEnd)
        .containsOnly(Optional.of(Duration.ofMillis(60_018)));
  }

  @Test
  @DisplayName(
      "Should leave the running producer in place when a request names a media segment past the advertised timeline")
  void shouldLeaveRunningProducerInPlaceWhenRequestNamesMediaSegmentPastTheAdvertisedTimeline() {
    var sixtySecondSession = sessionWithDurationBuilder(60).build();
    lifecycle.register(sixtySecondSession);
    lifecycle.startListedVariant(sixtySecondSession, firstListedVariant(sixtySecondSession));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recover(
            earliestArrivingSegmentRequestBuilder()
                .registration(sixtySecondSession.getRegistration())
                .segmentName("segment10.m4s")
                .build());

    assertThat(result).isEqualTo(RecoveryResult.SEGMENT_NOT_ADVERTISED);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(transcodeExecutor.getStopped()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should install no replacement attempt when a request names a media segment past the advertised timeline")
  void shouldInstallNoReplacementAttemptWhenRequestNamesMediaSegmentPastTheAdvertisedTimeline() {
    var sixtySecondSession = sessionWithDurationBuilder(60).build();
    lifecycle.register(sixtySecondSession);
    lifecycle.startListedVariant(sixtySecondSession, firstListedVariant(sixtySecondSession));
    transcodeExecutor.markDead(sixtySecondSession.getStreamSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recover(
            earliestArrivingSegmentRequestBuilder()
                .registration(sixtySecondSession.getRegistration())
                .segmentName("segment10.m4s")
                .build());

    assertThat(result).isEqualTo(RecoveryResult.SEGMENT_NOT_ADVERTISED);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  @Test
  @DisplayName("Should stop and replace the producer when its startup budget expires")
  void shouldStopAndReplaceProducerWhenItsStartupBudgetExpires() {
    var session = startedSession();
    recover(session);
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
    assertThat(transcodeExecutor.getStoppedVariants())
        .containsExactly(session.getStreamSessionId() + "/" + StreamSession.defaultVariant());
  }

  @Test
  @DisplayName("Should preserve the current attempt when its producer is healthy")
  void shouldPreserveCurrentAttemptWhenItsProducerIsHealthy() {
    var session = startedSession();
    var attempt = session.getHandle().orElseThrow().attemptId();

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attempt);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a stalled producer when its requested segment is published before replacement")
  void shouldKeepAStalledProducerWhenItsRequestedSegmentIsPublishedBeforeReplacement() {
    changeBeforeReplacementLookup(session -> storeDefaultSegments(session, 2, 2));
    var session = startedSession();
    var original = session.getHandle().orElseThrow();
    recover(session);
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(segmentStore.segmentExists(session.getRegistration(), "segment2.m4s")).isTrue();
    assertThat(session.getHandle()).contains(original);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should not resume for an older nearby request when a newer seek was suspended")
  void shouldNotResumeForAnOlderNearbyRequestWhenANewerSeekWasSuspended() {
    var session = startedSession();
    var id = session.getStreamSessionId();
    var label = StreamSession.defaultVariant();
    var older = lifecycle.prepareRequestedVariant(reg(id), label, "segment101.m4s");
    recover(lifecycle.prepareRequestedVariant(reg(id), label, "segment100.m4s"));
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    var suspended = session.getHandle().orElseThrow();

    assertThat(recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);
    assertThat(session.getHandle()).contains(suspended);
    assertThat(suspended.status()).isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should not resume for an older nearby request when a newer seek was suspended after another"
          + " variant failed")
  void shouldNotResumeForAnOlderNearbyRequestWhenASeekWasSuspendedAfterAnotherVariantFailed() {
    var session = startedLadderSession();
    var registration = session.getRegistration();
    var older = lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment101.m4s");
    recover(lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment100.m4s"));
    exhaust(session, "720p");
    assertThat(suspend(session)).isTrue();

    assertThat(recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);

    assertThat(session.getVariantHandle("480p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should start no job attempt when the player requests the failed variant of a suspended"
          + " stream session")
  void shouldStartNoJobAttemptWhenThePlayerRequestsTheFailedVariantOfASuspendedStreamSession() {
    var session = startedLadderSession();
    exhaust(session, "720p");
    assertThat(suspend(session)).isTrue();

    recover(lifecycle.prepareRequestedVariant(session.getRegistration(), "720p", "720p/init.mp4"));

    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should resume the suspended variant when another variant of its stream session failed")
  void shouldResumeTheSuspendedVariantWhenAnotherVariantOfItsStreamSessionFailed() {
    var session = startedLadderSession();
    exhaust(session, "720p");
    assertThat(suspend(session)).isTrue();

    assertThat(recoverAt(session.getStreamSessionId(), "480p", "480p/segment5.m4s"))
        .isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "480p")).isTrue();
    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
  }

  // The variant's job attempt ends, and no worker takes a replacement attempt.
  private void exhaust(StreamSession session, String variant) {
    var request =
        lifecycle.prepareRequestedVariant(
            session.getRegistration(), variant, variant + "/init.mp4");
    transcodeExecutor.markDead(session.getStreamSessionId(), variant);
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    recover(request);
    assertThat(session.getVariantHandle(variant).orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName(
      "Should leave a planned transition alone when status changes during target discovery")
  void shouldLeaveAPlannedTransitionAloneWhenStatusChangesDuringTargetDiscovery() {
    var session =
        recoverStalledAttemptAfter(current ->
            current.setHandle(
                current.getHandle().orElseThrow().withStatus(TranscodeStatus.SEEKING)));

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SEEKING);
  }

  @Test
  @DisplayName(
      "Should skip a replacement attempt when the handle disappears during target discovery")
  void shouldSkipAReplacementAttemptWhenTheHandleDisappearsDuringTargetDiscovery() {
    var session =
        recoverStalledAttemptAfter(
            current -> current.removeVariantHandle(StreamSession.defaultVariant()));

    assertThat(session.getHandle()).isEmpty();
  }

  private StreamSession recoverStalledAttemptAfter(Consumer<StreamSession> change) {
    changeBeforeReplacementLookup(change);
    var session = startedSession();
    recover(session);
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
    return session;
  }

  @Test
  @DisplayName("Should retain the switch and its deadline when a request prevents eviction")
  void shouldRetainTheSwitchAndItsDeadlineWhenARequestPreventsEviction() {
    var session = startedLadderSession();
    session.setLastAccessedAt(clock.instant());
    var id = session.getStreamSessionId();
    var request = lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment2.m4s");
    recover(request);
    var cutoff = session.getLastAccessedAt().plusSeconds(1);
    clock.advance(Duration.ofSeconds(3));
    runtimeRegistry.beforeNextRemoval(() -> runtimeRegistry.touch(reg(id), clock.instant()));

    assertThat(lifecycle.removeSessionIfLastAccessedBefore(reg(id), cutoff, _ -> {})).isEmpty();
    assertThat(lifecycle.isRequestedVariant(reg(id), "480p")).isFalse();
    assertThat(lifecycle.timeUntilStall(reg(id), "1080p")).isEqualTo(Duration.ofSeconds(19));
  }

  private UUID takeOverOnStop() {
    var newer = UUID.randomUUID();
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public void stopVariant(
              StreamSessionRegistration registration, String label, UUID attemptId) {
            var sessionId = registration.streamSessionId();
            var session = runtimeRegistry.findById(sessionId).orElseThrow();
            markDead(sessionId, label);
            var replacement =
                TranscodeRequest.builder()
                    .registration(registration)
                    .variantLabel(label)
                    .attemptId(newer)
                    .sourcePath(session.getSourcePath())
                    .transcodeDecision(session.getTranscodeDecision())
                    .encoderPreset(Optional.of(EncoderPreset.FASTER))
                    .build();
            session.setVariantHandle(label, start(replacement));
            super.stopVariant(registration, label, attemptId);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    return newer;
  }

  @Test
  @DisplayName("Should leave the new handle active when exhaustion stops the earlier attempt")
  void shouldLeaveTheNewHandleActiveWhenExhaustionStopsTheEarlierAttempt() {
    var newer = takeOverOnStop();
    var session = startedSession();
    recover(session);
    transcodeExecutor.setExecutionTargets(List.of());
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should leave the new attempt running when a relocation stops the earlier attempt")
  void shouldLeaveTheNewAttemptRunningWhenARelocationStopsTheEarlierAttempt() {
    var newer = takeOverOnStop();
    var session = startedSession();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName("Should retain the new handle when switch cleanup stops the previous attempt")
  void shouldRetainTheNewHandleWhenSwitchCleanupStopsThePreviousAttempt() {
    var newer = takeOverOnStop();
    var session = switchingLadderSession(lifecycle);
    var switched =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment2.m4s");

    lifecycle.completeVariantSwitch(switched);

    assertThat(session.getVariantHandle("480p").orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "480p")).isTrue();
  }

  @Test
  @DisplayName("Should reclaim no slot when a new attempt takes over during a stop")
  void shouldReclaimNoSlotWhenANewAttemptTakesOverDuringAStop() {
    var newer = takeOverOnStop();
    var session = switchingLadderSession(lifecycle);
    transcodeExecutor.limitJobSlots(2);

    assertThat(
            lifecycle.stopLeftVariantOfAnotherStreamSession(
                UUID.randomUUID(), session.getTranscodeDecision()))
        .isFalse();

    assertThat(session.getVariantHandle("480p").orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(transcodeExecutor.availableSlots()).isZero();
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @Test
  @DisplayName("Should keep a newer attempt when a stale stall observation reaches exhaustion")
  void shouldKeepANewerAttemptWhenAStaleStallObservationReachesExhaustion() {
    var newer = mintHandle(2L, TranscodeStatus.ACTIVE);
    changeBeforeReplacementLookup(session -> session.setHandle(newer));
    var session = startedSession();
    recover(session);
    transcodeExecutor.setExecutionTargets(List.of());
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle()).contains(newer);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeStatus.class,
      names = {"ACTIVE", "SUSPENDED"})
  @DisplayName("Should skip replacement when a producer appears live after death or failed resume")
  void shouldSkipReplacementWhenAProducerAppearsLiveAfterDeathOrFailedResume(
      TranscodeStatus status) {
    var observations = new ArrayDeque<>(List.of(false, true));
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
            return observations.remove();
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    var session = startedSession();
    if (status == TranscodeStatus.SUSPENDED) {
      lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
      transcodeExecutor.failUntargetedStarts();
    }

    var original = session.getHandle();
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle()).isEqualTo(original);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should keep a newer attempt when a stale stall observation reaches replacement")
  void shouldKeepANewerAttemptWhenAStaleStallObservationReachesReplacement() {
    var newer = mintHandle(2L, TranscodeStatus.ACTIVE);
    changeBeforeReplacementLookup(session -> session.setHandle(newer));
    var session = startedSession();
    recover(session);
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle()).contains(newer);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  private void changeBeforeReplacementLookup(Consumer<StreamSession> change) {
    var afterDiscovery = new ArrayDeque<Consumer<StreamSession>>();
    var recoveryTime = clock.instant().plusSeconds(16);
    runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public Optional<StreamSession> findById(UUID sessionId) {
            var found = super.findById(sessionId);
            var pendingChange = afterDiscovery.poll();
            if (pendingChange != null) {
              found.ifPresent(pendingChange);
            }

            return found;
          }
        };
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
            if (!clock.instant().isBefore(recoveryTime)) {
              afterDiscovery.add(change);
            }

            return super.executionTargets(requirements);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
  }

  @Test
  @DisplayName("Should advance to another target after a refused replacement dispatch")
  void shouldAdvanceToAnotherTargetAfterARefusedReplacementDispatch() {
    var session = startedSession();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should start the replacement attempt on the next worker when a worker refuses the encode at"
          + " its maximum number of encodes")
  void shouldStartTheReplacementAttemptOnTheNextWorkerWhenAWorkerRefusesTheEncodeAtItsMaximum() {
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    var session = startedEncodedSession(defaultProbeBuilder());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should try the only worker again on the next request when it refused the replacement"
          + " attempt at its maximum number of encodes")
  void shouldTryTheOnlyWorkerAgainOnTheNextRequestWhenItRefusedTheReplacementAttemptAtItsMaximum() {
    var session = startedEncodedSession(defaultProbeBuilder());
    transcodeExecutor.markDead(session.getStreamSessionId());
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);
    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 1);

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player switches to running when another variant's request"
          + " finds no free job slot and a served playlist kept that variant")
  void shouldKeepTheVariantThePlayerSwitchesToWhenAnotherFindsNoFreeSlotAfterAPlaylistKeptIt() {
    // The requested 360p takes the last of 2 job slots, and a served playlist that lists only 360p
    // keeps it before its segment reaches the player.
    transcodeExecutor.limitJobSlots(2);
    var session = startedLadderSession();
    var registration = session.getRegistration();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s"));
    lifecycle.prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    assertThat(lifecycle.startTopListedVariantUnlessOneRuns(session, List.of("360p"))).isTrue();

    lifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop the stream session's own left variant to start the switched variant when the"
          + " worker refuses the switched variant at its maximum number of encodes")
  void shouldStopTheOwnLeftVariantToStartTheSwitchedVariantWhenTheWorkerRefusesItAtItsMaximum() {
    var session = startedLadderSession();
    var id = session.getStreamSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment0.m4s"));
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 1);
    var switched = lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s");

    assertThat(recover(switched)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(reg(id), "1080p"))
        .contains(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should find no worker available when every worker refuses the replacement attempt at its"
          + " maximum number of encodes")
  void shouldFindNoWorkerAvailableWhenEveryWorkerRefusesTheReplacementAttemptAtItsMaximum() {
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    transcodeExecutor.limitEncodes(LIBX264_WORKER, 0);
    var session = startedEncodedSession(defaultProbeBuilder());
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
  }

  @Test
  @DisplayName(
      "Should try a worker that refused at its maximum number of encodes again when the next"
          + " worker's job attempt ends for another reason")
  void shouldTryAWorkerThatRefusedAtItsMaximumAgainWhenTheNextWorkersJobAttemptEndsOtherwise() {
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 0);
    var session = startedEncodedSession(defaultProbeBuilder());
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);
    transcodeExecutor.markDead(session.getStreamSessionId());
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 1);

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets())
        .containsExactly(LIBX264_WORKER, ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should stop the stream session's own left variant on a full worker when every worker refuses"
          + " the switched variant at its maximum number of encodes")
  void
      shouldStopTheOwnLeftVariantOnAFullWorkerWhenEveryWorkerRefusesTheSwitchedVariantAtItsMaximum() {
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    var session = startedLadderSession();
    var id = session.getStreamSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(reg(id), "480p", "480p/segment0.m4s"));
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 1);
    transcodeExecutor.limitEncodes(LIBX264_WORKER, 0);
    var switched = lifecycle.prepareRequestedVariant(reg(id), "1080p", "1080p/segment1.m4s");
    assertThat(recover(switched)).isEqualTo(RecoveryResult.WAITING);

    assertThat(recover(switched)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(reg(id), "1080p"))
        .contains(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should try a worker again on the next request when it refused the replacement attempt at its"
          + " maximum number of encodes while it could not run the variant")
  void
      shouldTryAWorkerAgainOnTheNextRequestWhenItRefusedAtItsMaximumWhileItCouldNotRunTheVariant() {
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    var session = startedEncodedSession(defaultProbeBuilder());
    transcodeExecutor.markDead(session.getStreamSessionId());
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.limitEncodes(LIBX264_WORKER, 0);
    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));
    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.limitEncodes(LIBX264_WORKER, 1);

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when the worker that refused the"
          + " replacement attempt at its maximum number of encodes can no longer run the variant")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenTheWorkerThatRefusedAsFullCanNoLongerRunIt() {
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER, ExecutionTargetId.LOCAL));
    var switchingId = startedLadderSession().getStreamSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(reg(switchingId), "480p", "480p/segment0.m4s"));
    lifecycle.prepareRequestedVariant(reg(switchingId), "1080p", "1080p/segment1.m4s");
    assertThat(transcodeExecutor.runningExecutionTarget(reg(switchingId), "480p"))
        .contains(LIBX264_WORKER);
    assertThat(transcodeExecutor.runningExecutionTarget(reg(switchingId), "1080p"))
        .contains(LIBX264_WORKER);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    var id = startedEncodedSession(defaultProbeBuilder()).getStreamSessionId();
    var variant = StreamSession.defaultVariant();
    transcodeExecutor.markDead(id);
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.limitEncodes(LIBX264_WORKER, 2);
    var request = lifecycle.prepareRequestedVariant(reg(id), variant, "segment1.m4s");
    assertThat(recover(request)).isEqualTo(RecoveryResult.WAITING);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));

    assertThat(recover(request)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(transcodeExecutor.runningExecutionTarget(reg(switchingId), "480p"))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName("Should retry a refused worker when a replacement stores new output during dispatch")
  void shouldRetryARefusedWorkerWhenAReplacementStoresNewOutputDuringDispatch() {
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
            var start = super.start(request, target);
            if (target.equals(LIBX264_WORKER) && start instanceof TargetedStart.Accepted) {
              segmentStore.addSegment(request.registration(), "segment1.m4s", new byte[] {1});
            }

            return start;
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>());
    var id = startedSession().getStreamSessionId();
    var variant = StreamSession.defaultVariant();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.markDead(id);
    recover(lifecycle.prepareRequestedVariant(reg(id), variant, "segment1.m4s"));
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);

    transcodeExecutor.acceptTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.markDead(id);
    recover(lifecycle.prepareRequestedVariant(reg(id), variant, "segment2.m4s"));

    assertThat(transcodeExecutor.getStartedTargets())
        .containsExactly(LIBX264_WORKER, ExecutionTargetId.LOCAL);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 1, 2);
  }

  // Nothing may take the failure for the worker's refusal: another worker would then run the
  // variant beside the one that accepted it.
  @Test
  @DisplayName(
      "Should fail the recovery and start no second job attempt when a step after a worker accepted"
          + " the replacement fails")
  void shouldFailTheRecoveryAndStartNoSecondJobAttemptWhenAStepAfterAnAcceptedReplacementFails() {
    var session = startedSession();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());
    var failure = new TranscodeException("Cannot read the worker of the accepted replacement");
    transcodeExecutor.runBeforeNextRunningExecutionTargetRead(() -> {
      assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
      throw failure;
    });

    assertThatThrownBy(() -> recover(session)).isSameAs(failure);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName(
      "Should send an audio request to the variant of the newest seek when an older request"
          + " recovers after that seek")
  void shouldSendAnAudioRequestToTheNewestSeeksVariantWhenAnOlderRequestRecoversAfterThatSeek() {
    var session = startedLadderSession();
    var registration = session.getRegistration();
    var older = lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/segment1.m4s");
    var seek = lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/segment40.m4s");

    assertThat(recover(seek)).isEqualTo(RecoveryResult.WAITING);
    assertThat(recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);

    var audio = lifecycle.prepareAudioRenditionRequest(registration, 1, "init.mp4");
    assertThat(audio.variantLabel()).isEqualTo("1080p");
    assertThat(session.getVariantHandle("1080p"))
        .map(TranscodeHandle::startSequenceNumber)
        .contains(40);
  }

  @Test
  @DisplayName("Should recover on an execution target when a suspended session cannot resume")
  void shouldRecoverOnExecutionTargetWhenSuspendedSessionCannotResume() {
    var session = startedSession();
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    transcodeExecutor.failUntargetedStarts();

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName("Should mark the copy handle failed when a terminal output mismatch ends recovery")
  void shouldMarkTheCopyHandleFailedWhenATerminalOutputMismatchEndsRecovery() {
    var session = startedSession();
    var attemptId = session.getHandle().orElseThrow().attemptId();
    var startedRequests = transcodeExecutor.getStartedRequests();
    transcodeExecutor.failTerminally(session.getRegistration(), TranscodeFailure.OUTPUT_MISMATCH);

    assertThat(recover(session)).isEqualTo(RecoveryResult.FAILED_TERMINALLY);

    assertThat(runtimeRegistry.findById(session.getStreamSessionId()).orElseThrow().getHandle())
        .contains(session.getHandle().orElseThrow().withStatus(TranscodeStatus.FAILED));
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptId);
    assertThat(transcodeExecutor.getStartedRequests()).isEqualTo(startedRequests);
    assertThat(
            transcodeExecutor.terminalFailure(
                session.getRegistration(), StreamSession.defaultVariant()))
        .contains(TranscodeFailure.OUTPUT_MISMATCH);
  }

  @Test
  @DisplayName(
      "Should find no worker available for a suspended session when neither resume nor recovery can"
          + " start a producer")
  void shouldFindNoWorkerAvailableWhenNeitherResumeNorRecoveryCanStartASuspendedSessionsProducer() {
    var session = startedSession();
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    transcodeExecutor.failUntargetedStarts();
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName(
      "Should request the rotated size when a session without a ladder starts an upright phone recording")
  void shouldRequestTheRotatedSizeWhenASessionWithoutALadderStartsAnUprightPhoneRecording() {
    var session =
        defaultSessionBuilder()
            .mediaProbe(
                defaultProbeBuilder()
                    .videoPlaybackFacts(
                        Optional.of(
                            VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                                .streamIndex(0)
                                .rotationDegrees(OptionalInt.of(-90))
                                .build()))
                    .build())
            .build();
    lifecycle.register(session);

    lifecycle.startListedVariant(session, firstListedVariant(session));

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.width()).isEqualTo(1080);
    assertThat(request.height()).isEqualTo(1920);
  }

  @Test
  @DisplayName("Should retain the variant geometry when recovering one ABR producer")
  void shouldRetainVariantGeometryWhenRecoveringOneAbrProducer() {
    var session = startedLadderSession();
    transcodeExecutor.markDead(session.getStreamSessionId(), "480p");

    var result =
        recover(
            earliestArrivingSegmentRequestBuilder()
                .registration(session.getRegistration())
                .variantLabel("480p")
                .segmentName("480p/segment2.m4s")
                .build());

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.variantLabel()).isEqualTo("480p");
    assertThat(request.width()).isEqualTo(854);
    assertThat(request.height()).isEqualTo(480);
    assertThat(request.bitrate()).isEqualTo(1_500_000L);
    assertThat(request.attemptId())
        .isEqualTo(session.getVariantHandle("480p").orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should leave the job attempt at the newer request's segment when an older request recovers after the newer request relocated the variant")
  void
      shouldLeaveTheJobAttemptAtTheNewerRequestsSegmentWhenAnOlderRequestRecoversAfterTheNewerRequestRelocatedTheVariant() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment1.m4s");
    var newer =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment100.m4s");
    recover(newer);

    var result = recover(older);

    assertThat(result).isEqualTo(RecoveryResult.SUPERSEDED);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 100);
    assertThat(session.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(100);
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at the newer request's segment when an older request recovers first after the job attempt that the newer request started dies")
  void
      shouldReplaceTheJobAttemptAtTheNewerRequestsSegmentWhenAnOlderRequestRecoversFirstAfterTheJobAttemptThatTheNewerRequestStartedDies() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment101.m4s");
    recover(older);
    var newer =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment100.m4s");
    recover(newer);
    transcodeExecutor.markDead(sessionId);

    var olderResult = recover(older);
    var newerResult = recover(newer);

    assertThat(olderResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(newerResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 101, 100, 100);
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at the first segment it did not store when a later superseded request recovers first after the job attempt dies")
  void
      shouldReplaceTheJobAttemptAtTheFirstSegmentItDidNotStoreWhenALaterSupersededRequestRecoversFirstAfterTheJobAttemptDies() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    var first =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment101.m4s");
    recover(first);
    var second =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment102.m4s");
    recover(second);
    var seek =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment100.m4s");
    recover(seek);
    segmentStore.addSegment(reg(sessionId), "segment100.m4s", new byte[] {1});
    transcodeExecutor.markDead(sessionId);

    var secondResult = recover(second);
    var firstResult = recover(first);

    assertThat(secondResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(firstResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 101, 100, 101);
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at the newer request's segment when the newer request's relocation stops the job attempt and its new job attempt fails to start")
  void
      shouldReplaceTheJobAttemptAtTheNewerRequestsSegmentWhenTheNewerRequestsRelocationStopsTheJobAttemptAndItsNewJobAttemptFailsToStart() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment100.m4s");
    recover(older);
    transcodeExecutor.failUntargetedStarts();
    var newer =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment300.m4s");

    var result = recover(newer);

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 100, 300);
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at the newer request's segment when the newer request's resume fails to start a job attempt")
  void
      shouldReplaceTheJobAttemptAtTheNewerRequestsSegmentWhenTheNewerRequestsResumeFailsToStartAJobAttempt() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment100.m4s");
    recover(older);
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    transcodeExecutor.failUntargetedStarts();
    var newer =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment300.m4s");

    var result = recover(newer);

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 100, 300);
  }

  @Test
  @DisplayName(
      "Should relocate the variant to an older held request's segment when the newer of two held requests replaced their stalled job attempt at its own segment")
  void
      shouldRelocateTheVariantToAnOlderHeldRequestsSegmentWhenTheNewerOfTwoHeldRequestsReplacedTheirStalledJobAttemptAtItsOwnSegment() {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    publishDefaultSegments(session, 0, 4);
    var older =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment5.m4s");
    var newer =
        lifecycle.prepareRequestedVariant(
            reg(sessionId), StreamSession.defaultVariant(), "segment6.m4s");
    recover(older);
    recover(newer);
    clock.advance(Duration.ofSeconds(11));

    var newerResult = recover(newer);
    var olderResult = recover(older);

    assertThat(newerResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(olderResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 6, 5);
  }

  @Test
  @DisplayName(
      "Should replace a dead variant at the current segment when its initialization segment is requested")
  void shouldReplaceADeadVariantAtTheCurrentSegmentWhenItsInitializationSegmentIsRequested() {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    var request = lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/init.mp4");
    recoverAt(sessionId, "480p", "480p/segment50.m4s");
    transcodeExecutor.markDead(sessionId, "1080p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result = recover(request);

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(replacement -> {
          assertThat(replacement.variantLabel()).isEqualTo("1080p");
          assertThat(replacement.startSequenceNumber()).isEqualTo(50);
        });
  }

  @ParameterizedTest(name = "stored: {0}")
  @CsvSource({"false, 30", "true, 31"})
  @DisplayName(
      "Should start a variant where the player needs its next segment when its initialization segment is requested")
  void shouldStartAVariantWhereThePlayerNeedsItsNextSegmentWhenItsInitializationSegmentIsRequested(
      boolean newestRequestedSegmentStored, int expectedStart) {
    var session = startedLadderSession();
    var sessionId = session.getStreamSessionId();
    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment30.m4s");
    if (newestRequestedSegmentStored) {
      segmentStore.addSegment(reg(sessionId), "480p/segment30.m4s", new byte[] {1});
    }

    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/init.mp4");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(request -> {
          assertThat(request.variantLabel()).isEqualTo("1080p");
          assertThat(request.startSequenceNumber()).isEqualTo(expectedStart);
        });
  }

  @Test
  @DisplayName(
      "Should start a variant at the last advertised segment when its initialization segment is requested after the player received that segment")
  void
      shouldStartAVariantAtTheLastAdvertisedSegmentWhenItsInitializationSegmentIsRequestedAfterThePlayerReceivedThatSegment() {
    var session =
        defaultLadderSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofSeconds(60)).build())
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var sessionId = session.getStreamSessionId();
    segmentStore.addSegment(reg(sessionId), "480p/segment9.m4s", new byte[] {1});
    assertThat(
            StoredSegments.bytes(coordinator.deliver(reg(sessionId), "480p", "480p/segment9.m4s")))
        .containsExactly(1);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(reg(sessionId), "1080p", "1080p/init.mp4");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(request -> assertThat(request.startSequenceNumber()).isEqualTo(9));
  }

  @Test
  @DisplayName("Should report session gone when recovery follows the end of the stream session")
  void shouldReportSessionGoneWhenRecoveryFollowsTheEndOfTheStreamSession() {
    var session = startedSession();
    lifecycle.removeSession(session.getRegistration());

    assertThat(recover(session)).isEqualTo(RecoveryResult.SESSION_GONE);
  }

  @Test
  @DisplayName("Should leave the producer alone when the requested segment already exists")
  void shouldLeaveProducerAloneWhenRequestedSegmentAlreadyExists() {
    var session = startedSession();
    var attempt = session.getHandle().orElseThrow().attemptId();
    segmentStore.addSegment(session.getRegistration(), "segment2.m4s", new byte[] {1});

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attempt);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeStatus.class,
      names = {"STOPPED", "STARTING", "SEEKING"})
  @DisplayName("Should leave a planned transition alone when recovery observes its handle")
  void shouldLeavePlannedTransitionAloneWhenRecoveryObservesItsHandle(TranscodeStatus status) {
    var session = startedSession();
    var handle = session.getHandle().orElseThrow().withStatus(status);
    session.setHandle(handle);
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle()).contains(handle);
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should recover a suspended variant when its siblings keep the session live")
  void shouldRecoverSuspendedVariantWhenItsSiblingsKeepSessionLive() {
    var session = startedLadderSession();
    var starting =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/init.mp4");
    var sibling = session.getVariantHandle("480p").orElseThrow();
    var suspended =
        session.getVariantHandle("1080p").orElseThrow().withStatus(TranscodeStatus.SUSPENDED);
    session.setVariantHandle("1080p", suspended);
    transcodeExecutor.markDead(session.getStreamSessionId(), "1080p");

    var result =
        recover(
            SegmentRequest.builder()
                .registration(session.getRegistration())
                .variantLabel("1080p")
                .segmentName("1080p/segment2.m4s")
                .arrival(starting.arrival() + 1)
                .build());

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(session.getVariantHandle("1080p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(session.getVariantHandle("480p")).contains(sibling);
  }

  @Test
  @DisplayName("Should revive an exhausted variant when a new target becomes eligible")
  void shouldReviveExhaustedVariantWhenNewTargetBecomesEligible() {
    var session = startedSession();
    transcodeExecutor.markDead(session.getStreamSessionId());
    transcodeExecutor.afterEachStart(
        started -> transcodeExecutor.markDead(started.registration().streamSessionId()));
    recover(session);
    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);
    transcodeExecutor.afterEachStart(_ -> {});
    var newTarget = new ExecutionTargetId("new-worker");
    transcodeExecutor.setExecutionTargets(List.of(newTarget));

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(newTarget);
  }

  @Test
  @DisplayName(
      "Should keep an exhausted encode exhausted when the only new target cannot encode its codec family")
  void shouldKeepAnExhaustedEncodeExhaustedWhenTheOnlyNewTargetCannotEncodeItsCodecFamily() {
    var session = defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("av1")).build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    recover(session);
    clock.advance(Duration.ofSeconds(16));
    recover(session);
    // The replacement encodes from segment 2, so its preroll segment adds 6 s to its startup
    // budget.
    clock.advance(Duration.ofSeconds(22));
    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);
    var h264OnlyTarget = new ExecutionTargetId("h264-only-worker");
    transcodeExecutor.setTargetEncodableVideoCodecFamilies(h264OnlyTarget, Set.of("h264"));
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, h264OnlyTarget));

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName("Should stop the final stalled producer when every target has been tried")
  void shouldStopFinalStalledProducerWhenEveryTargetHasBeenTried() {
    var session = startedSession();
    recover(session);
    clock.advance(Duration.ofSeconds(16));
    recover(session);
    clock.advance(Duration.ofSeconds(16));

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isFalse();
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  // Each action finds under the lock that the start is gone, so the stop does not hold that lock.
  @ParameterizedTest(name = "{0}")
  @EnumSource(LateAction.class)
  @DisplayName(
      "Should start no job attempt and wait for nothing when an action reaches an ended start whose"
          + " stop hangs")
  void shouldStartNoJobAttemptWhenAnActionReachesAnEndedStartWhoseStopHangs(LateAction late)
      throws Exception {
    var ended = switchingLadderSession(lifecycle);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    try (var cleanup =
        HangingCleanup.of(transcodeExecutor::duringNextStreamSessionEnd, () -> end(ended))) {
      BoundedTask.runWithin(Duration.ofSeconds(2), () -> late.action.accept(lifecycle, ended));
      cleanup.finish();
    }

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
    assertThat(runtimeRegistry.findAll()).isEmpty();
  }

  @RequiredArgsConstructor
  private enum LateAction {
    START_OF_THE_FIRST_VARIANT((producers, ended) -> {
      var firstListed = firstListedVariant(ended);
      assertThatThrownBy(() -> producers.startListedVariant(ended, firstListed))
          .isInstanceOf(SessionNotFoundException.class);
    }),
    VIDEO_REQUEST((producers, ended) ->
        producers.prepareRequestedVariant(ended.getRegistration(), "720p", "720p/segment0.m4s")),
    AUDIO_REQUEST((producers, ended) ->
        producers.prepareAudioRenditionRequest(ended.getRegistration(), 1, "segment0.m4s")),
    RECOVERY((producers, ended) ->
        producers.recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(ended.getRegistration())
                .variantLabel("1080p")
                .segmentName("1080p/segment100.m4s")
                .build())),
    PROGRESS((producers, ended) ->
        producers.restartStallClock(
            ended.getRegistration(),
            "1080p",
            ended.getVariantHandle("1080p").orElseThrow().attemptId())),
    COMPLETION((producers, ended) ->
        producers.settleCompletedJobAttempt(completionEndingEarly(ended, "1080p", 40))),
    SUSPENSION((producers, ended) ->
        producers.suspendIfLastAccessedBefore(ended.getRegistration(), Instant.MAX)),
    ROOM_FOR_ANOTHER_STREAM_SESSION((producers, ended) ->
        producers.stopLeftVariantOfAnotherStreamSession(
            UUID.randomUUID(), ended.getTranscodeDecision()));

    private final BiConsumer<ProducerLifecycleService, StreamSession> action;
  }

  @Test
  @DisplayName("Should stop every producer when the ended start has left the registry")
  void shouldStopEveryProducerWhenTheEndedStartHasLeftTheRegistry() {
    var session = startedSession();
    lifecycle.removeSession(session.getRegistration());

    lifecycle.stopEndedStreamSession(session.getRegistration());

    assertThat(transcodeExecutor.getStopped()).contains(session.getStreamSessionId());
    assertThat(
            transcodeExecutor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isFalse();
  }

  @Test
  @DisplayName("Should carry the chosen encoder and preset when a suspended stream session resumes")
  void shouldCarryTheChosenEncoderAndPresetWhenASuspendedStreamSessionResumes() {
    var session = sessionChoosingLibx264(abrSessionBuilder());
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), "1080p", "1080p/segment5.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::pinnedEncoder, TranscodeRequest::encoderPreset)
        .containsExactly(Optional.of(libx264()), Optional.of(EncoderPreset.SLOWER));
  }

  @Test
  @DisplayName("Should carry no encoder and no preset when the variant copies the video")
  void shouldCarryNoEncoderAndNoPresetWhenTheVariantCopiesTheVideo() {
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER));

    startedSession();

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::pinnedEncoder, TranscodeRequest::encoderPreset)
        .containsExactly(Optional.empty(), Optional.empty());
  }

  @Test
  @DisplayName(
      "Should run a replacement attempt only on a worker with the chosen encoder backend when recovering a dead producer")
  void shouldRunReplacementAttemptOnlyOnWorkerWithChosenEncoderBackendWhenRecoveringDeadProducer() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
    assertThat(transcodeExecutor.getStartedRequests().getLast().pinnedEncoder())
        .contains(libx264());
  }

  @Test
  @DisplayName(
      "Should run a replacement attempt only on a keyframe-verified worker when the chosen encoder is keyframe-verified")
  void
      shouldRunReplacementAttemptOnlyOnKeyframeVerifiedWorkerWhenChosenEncoderIsKeyframeVerified() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setTargetEncoders(
        UNVERIFIED_LIBX264_WORKER, List.of(libx264NotKeyframeVerified()));
    transcodeExecutor.setExecutionTargets(List.of(UNVERIFIED_LIBX264_WORKER, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
    assertThat(transcodeExecutor.getStartedRequests().getLast().pinnedEncoder())
        .contains(libx264());
  }

  @Test
  @DisplayName(
      "Should find no worker available when only a worker without keyframe verification has the chosen encoder backend")
  void
      shouldFindNoWorkerAvailableWhenOnlyWorkerWithoutKeyframeVerificationHasChosenEncoderBackend() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setTargetEncoders(
        UNVERIFIED_LIBX264_WORKER, List.of(libx264NotKeyframeVerified()));
    transcodeExecutor.setExecutionTargets(List.of(UNVERIFIED_LIBX264_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should find no worker available without starting an attempt when no worker has the chosen encoder backend")
  void shouldFindNoWorkerAvailableWithoutStartingAttemptWhenNoWorkerHasChosenEncoderBackend() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));
    transcodeExecutor.markDead(session.getStreamSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName(
      "Should still find no worker available when only a worker without the chosen encoder backend joins")
  void shouldStillFindNoWorkerAvailableWhenOnlyWorkerWithoutChosenEncoderBackendJoins() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of());
    transcodeExecutor.markDead(session.getStreamSessionId());
    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should relocate a variant onto its chosen encoder backend when another backend is listed first")
  void shouldRelocateAVariantOntoItsChosenEncoderBackendWhenAnotherBackendIsListedFirst() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::pinnedEncoder)
        .isEqualTo(Optional.of(libx264()));
    assertThat(
            transcodeExecutor.runningExecutionTarget(
                session.getRegistration(), StreamSession.defaultVariant()))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName("Should start no relocation when no worker has the chosen encoder backend")
  void shouldStartNoRelocationWhenNoWorkerHasChosenEncoderBackend() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(result).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);
    assertThat(startedSince(startedBefore)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should resume a suspended variant on its chosen encoder backend when another backend is listed first")
  void shouldResumeASuspendedVariantOnItsChosenEncoderBackendWhenAnotherBackendIsListedFirst() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(
            transcodeExecutor.runningExecutionTarget(
                session.getRegistration(), StreamSession.defaultVariant()))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should find no worker available for a suspended variant when no worker has its chosen encoder backend")
  void shouldFindNoWorkerAvailableForSuspendedVariantWhenNoWorkerHasItsChosenEncoderBackend() {
    var session = sessionChoosingLibx264(defaultSessionBuilder());
    lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));

    assertThat(recover(session)).isEqualTo(RecoveryResult.NO_WORKER_AVAILABLE);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName("Should carry the chosen preset when replacement attempts start for a dead producer")
  void shouldCarryTheChosenPresetWhenReplacementAttemptsStartForADeadProducer() {
    var session = sessionChoosingLibx264(abrSessionBuilder());
    transcodeExecutor.markDead(session.getStreamSessionId(), "1080p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    recover(
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .variantLabel("1080p")
            .segmentName("1080p/segment2.m4s")
            .build());
    recoverAt(session.getStreamSessionId(), "1080p", "1080p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .hasSize(2)
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(Optional.of(EncoderPreset.SLOWER));
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::attemptId)
        .doesNotHaveDuplicates();
  }

  @Test
  @DisplayName(
      "Should run a later variant's first job attempt on its chosen encoder when the player switches to it")
  void shouldRunALaterVariantsFirstJobAttemptOnItsChosenEncoderWhenThePlayerSwitchesToIt() {
    var session = sessionChoosingLibx264(defaultLadderSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));

    lifecycle.prepareRequestedVariant(session.getRegistration(), "720p", "720p/segment3.m4s");

    assertThat(transcodeExecutor.getStartedRequests().getLast())
        .extracting(
            TranscodeRequest::variantLabel,
            TranscodeRequest::pinnedEncoder,
            TranscodeRequest::encoderPreset)
        .containsExactly("720p", Optional.of(libx264()), Optional.of(EncoderPreset.SLOWER));
    assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "720p"))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName("Should run a stopped variant's chosen encoder when the variant starts again")
  void shouldRunAStoppedVariantsChosenEncoderWhenTheVariantStartsAgain() {
    var session = sessionChoosingLibx264(defaultLadderSessionBuilder());
    var sessionId = session.getStreamSessionId();
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));
    lifecycle.prepareRequestedVariant(reg(sessionId), "720p", "720p/segment3.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("720p");

    lifecycle.prepareRequestedVariant(reg(sessionId), "480p", "480p/segment9.m4s");

    assertThat(transcodeExecutor.getStartedRequests().getLast())
        .extracting(
            TranscodeRequest::variantLabel,
            TranscodeRequest::pinnedEncoder,
            TranscodeRequest::encoderPreset)
        .containsExactly("480p", Optional.of(libx264()), Optional.of(EncoderPreset.SLOWER));
  }

  // Every variant of the session chose libx264 at the slower preset, and its first-listed variant
  // runs on the libx264 worker. The NVENC worker advertises h264_nvenc.
  private StreamSession sessionChoosingLibx264(StreamSession.StreamSessionBuilder builder) {
    var draft = builder.build();
    var chosen = new VariantEncoder(libx264(), EncoderPreset.SLOWER);
    var labels =
        draft.getVariants().isEmpty()
            ? List.of(StreamSession.defaultVariant())
            : draft.getVariants().stream().map(QualityVariant::label).toList();
    var session =
        builder
            .transcodeDecision(fullTranscodeDecision("h264"))
            .variantEncoders(
                labels.stream().collect(Collectors.toUnmodifiableMap(label -> label, _ -> chosen)))
            .build();
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER));
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private List<TranscodeRequest> startedSince(int startedBefore) {
    var started = transcodeExecutor.getStartedRequests();
    return started.subList(startedBefore, started.size());
  }

  // Keyframes every 5.005 s present 42 ms after they decode, so a segment's first keyframe lies
  // inside its interval but never at its grid start. Segment 2, [12 s, 18 s), opens at the keyframe
  // that decodes at 15.015 s; segment 5 at 30.03 s; segment 100 at 600.6 s.
  private StreamSession startedIrregularCopySession() {
    var keyframes =
        LongStream.iterate(0, time -> time <= 7_200_000, time -> time + 5_005)
            .mapToObj(time -> new KeyframePosition(time + 42, time))
            .toList();
    return startedCopySession(defaultProbeBuilder().keyframes(knownKeyframes(keyframes)));
  }

  // A 20 s source with keyframes at 0, 6 and 12 s: the grid's last interval, [18 s, 20 s), holds
  // no keyframe and joins segment 2, so the copy advertises 6, 6 and 8 s.
  private StreamSession startedCopySessionWhoseLastSegmentAbsorbsTheFinalGridInterval() {
    var keyframes =
        LongStream.of(0, 6_000, 12_000).mapToObj(time -> new KeyframePosition(time, time)).toList();
    return startedCopySession(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(20))
            .keyframes(knownKeyframes(keyframes)));
  }

  // Keyframes 10 s apart over 2 h open segments in the 6 s slots 0, 1, 3, 5, 6, 8 and so on: every
  // slot without a keyframe merges into the segment before it.
  private StreamSession startedMergedCopySession() {
    var keyframes =
        LongStream.iterate(0, time -> time <= 7_200_000, time -> time + 10_000)
            .mapToObj(time -> new KeyframePosition(time, time))
            .toList();
    return startedCopySession(defaultProbeBuilder().keyframes(knownKeyframes(keyframes)));
  }

  private StreamSession startedCopySession(MediaProbe.MediaProbeBuilder probe) {
    var session = defaultSessionBuilder().mediaProbe(probe.build()).build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private static KeyframeKnowledge.Known knownKeyframes(List<KeyframePosition> keyframes) {
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(keyframes)
            .build());
  }

  // The header states 30 s for the container and for each stream. A keyframe packet scan read the
  // video's end at 14.166 s and the audio's at 14.25 s. An encode pads up to the advertised end
  // and a copy's playlist lists up to it, so both sessions' job attempts carry the same end.
  @Test
  @DisplayName(
      "Should advertise the same end to a copy's and an encode's job attempt when the container"
          + " header overstates the source's length")
  void
      shouldAdvertiseTheSameEndToACopysAndAnEncodesJobAttemptWhenTheHeaderOverstatesTheSourcesLength() {
    startedCopySession(truncatedSourceProbe());
    startedEncodedSession(truncatedSourceProbe());

    assertThat(transcodeExecutor.getStartedRequests())
        .hasSize(2)
        .extracting(TranscodeRequest::mediaSegmentCount, TranscodeRequest::advertisedEnd)
        .containsOnly(tuple(3, Optional.of(Duration.ofMillis(14_250))));
  }

  private static MediaProbe.MediaProbeBuilder truncatedSourceProbe() {
    var learned =
        LearnedStreamEnd.builder()
            .mediaFileId(UUID.randomUUID())
            .snapshot(new SourceFileSnapshot(1, Instant.EPOCH))
            .fromPacketScan(true);
    return defaultProbeBuilder()
        .duration(Duration.ofSeconds(30))
        .keyframes(knownKeyframes(keyframesPresentingAt(0, 6_000, 12_000)))
        .streams(
            List.of(
                StreamInfo.builder()
                    .index(0)
                    .codecType("video")
                    .endTime(Optional.of(Duration.ofSeconds(30)))
                    .build(),
                StreamInfo.builder()
                    .index(1)
                    .codecType("audio")
                    .endTime(Optional.of(Duration.ofSeconds(30)))
                    .build()))
        .build()
        .withLearnedEndTimes(
            List.of(
                learned.streamIndex(0).endTime(Duration.ofMillis(14_166)).build(),
                learned.streamIndex(1).endTime(Duration.ofMillis(14_250)).build()))
        .toBuilder();
  }

  @Test
  @DisplayName("Should start a copy attempt at segment 0 without a keyframe seek")
  void shouldStartACopyAttemptAtSegment0WithoutAKeyframeSeek() {
    startedIrregularCopySession();

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::keyframeSeekPosition)
        .isEqualTo(Optional.empty());
  }

  @Test
  @DisplayName("Should start a copy attempt at its segment's first keyframe when it is relocated")
  void shouldStartACopyAttemptAtItsSegmentsFirstKeyframeWhenItIsRelocated() {
    var session = startedIrregularCopySession();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(100);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(600_600));
  }

  @Test
  @DisplayName(
      "Should start a copy attempt at its merged segment's keyframe with the session's segment list"
          + " when it is relocated")
  void
      shouldStartACopyAttemptAtItsMergedSegmentsKeyframeWithTheSessionsSegmentListWhenItIsRelocated() {
    var session = startedMergedCopySession();

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment3.m4s");

    var first = transcodeExecutor.getStartedRequests().getFirst();
    var relocated = transcodeExecutor.getStartedRequests().getLast();
    assertThat(first.exactSegmentStarts().orElseThrow().ticks()).hasSize(720);
    assertThat(relocated.startSequenceNumber()).isEqualTo(3);
    assertThat(relocated.keyframeSeekPosition()).hasValue(Duration.ofSeconds(30));
    assertThat(relocated.exactSegmentStarts()).isEqualTo(first.exactSegmentStarts());
  }

  // Keyframes 30 s apart over 2 h open segments in the 6 s slots 0, 5, 10 and so on. Segment 0
  // runs 30 s, so a request for segment 1 while the copy produces segment 0 is the next segment,
  // not a seek past the relocation gap.
  @Test
  @DisplayName(
      "Should keep the copy running when the next segment is requested while a long merged segment"
          + " is produced")
  void shouldKeepTheCopyRunningWhenTheNextSegmentIsRequestedWhileALongMergedSegmentIsProduced() {
    var keyframes =
        LongStream.iterate(0, time -> time <= 7_200_000, time -> time + 30_000)
            .mapToObj(time -> new KeyframePosition(time, time))
            .toList();
    var session = startedCopySession(defaultProbeBuilder().keyframes(knownKeyframes(keyframes)));

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @Test
  @DisplayName("Should start a replacement copy attempt at its segment's first keyframe")
  void shouldStartAReplacementCopyAttemptAtItsSegmentsFirstKeyframe() {
    var session = startedIrregularCopySession();
    transcodeExecutor.markDead(session.getStreamSessionId());

    recover(session);

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(15_015));
  }

  @Test
  @DisplayName(
      "Should start at the requested segment's first keyframe when a suspended copy session resumes")
  void shouldStartAtTheRequestedSegmentsFirstKeyframeWhenASuspendedCopySessionResumes() {
    var session = startedIrregularCopySession();
    suspendHandle(session);

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(5);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(30_030));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(CopyRestart.class)
  @DisplayName(
      "Should carry the first attempt's exact segment starts when a copy session starts another attempt")
  void shouldCarryTheFirstAttemptsExactSegmentStartsWhenACopySessionStartsAnotherAttempt(
      CopyRestart restart) {
    var session = startedIrregularCopySession();
    var first = transcodeExecutor.getStartedRequests().getFirst();

    var later =
        switch (restart) {
          case RELOCATION -> relocatedRequest(session, 100);
          case REPLACEMENT -> replacementRequest(session, 2);
          case RESUME -> resumedRequest(session, 5);
        };

    // Segment 1, [6 s, 12 s), opens at the keyframe that presents at 10.052 s.
    assertThat(first.exactSegmentStarts())
        .hasValueSatisfying(starts -> {
          assertThat(starts.ticks()).hasSize(first.mediaSegmentCount()).startsWith(0L, 10_052L);
          assertThat(starts.timeBase()).isEqualTo(new Fraction(1, 1_000));
        });
    assertThat(later.exactSegmentStarts()).isEqualTo(first.exactSegmentStarts());
  }

  enum CopyRestart {
    RELOCATION,
    REPLACEMENT,
    RESUME
  }

  private TranscodeRequest resumedRequest(StreamSession session, int segmentIndex) {
    suspendHandle(session);
    return relocatedRequest(session, segmentIndex);
  }

  @Test
  @DisplayName(
      "Should send no exact segment starts when a relocated attempt encodes a source whose keyframes are known")
  void shouldSendNoExactSegmentStartsWhenARelocatedAttemptEncodesASourceWhoseKeyframesAreKnown() {
    var session =
        startedEncodedSession(
            MPEG_TS, List.of(new KeyframePosition(0, 0), new KeyframePosition(6_000, 6_000)));

    var request = relocatedRequest(session, 100);

    assertThat(request.exactSegmentStarts()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start a replacement copy attempt at its first keyframe when its segment absorbs the final grid interval")
  void
      shouldStartAReplacementCopyAttemptAtItsFirstKeyframeWhenItsSegmentAbsorbsTheFinalGridInterval() {
    var session = startedCopySessionWhoseLastSegmentAbsorbsTheFinalGridInterval();
    transcodeExecutor.markDead(session.getStreamSessionId());

    recover(session);

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofSeconds(12));
    assertThat(request.mediaSegmentCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should resume a suspended copy session at its first keyframe when its segment absorbs the final grid interval")
  void
      shouldResumeASuspendedCopySessionAtItsFirstKeyframeWhenItsSegmentAbsorbsTheFinalGridInterval() {
    var session = startedCopySessionWhoseLastSegmentAbsorbsTheFinalGridInterval();
    suspendHandle(session);

    recoverAt(session.getStreamSessionId(), StreamSession.defaultVariant(), "segment2.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofSeconds(12));
    assertThat(request.mediaSegmentCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should refuse the final grid interval as an unadvertised copy segment when the last segment absorbs it")
  void shouldRefuseTheFinalGridIntervalAsAnUnadvertisedCopySegmentWhenTheLastSegmentAbsorbsIt() {
    var session = startedCopySessionWhoseLastSegmentAbsorbsTheFinalGridInterval();
    transcodeExecutor.markDead(session.getStreamSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        recover(
            earliestArrivingSegmentRequestBuilder()
                .registration(session.getRegistration())
                .segmentName("segment3.m4s")
                .build());

    assertThat(result).isEqualTo(RecoveryResult.SEGMENT_NOT_ADVERTISED);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  // Segment 100 starts at 600 s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("keyframesThatAreNotKnown")
  @DisplayName(
      "Should send the time that the worker's keyframe search reads before, and no keyframe seek"
          + " position, when a relocated attempt encodes a source whose keyframes are not known")
  void shouldSendTheKeyframeSearchTimeWhenARelocatedAttemptEncodesASourceWhoseKeyframesAreNotKnown(
      KeyframeKnowledge keyframes) {
    var session =
        startedEncodedSession(
            defaultProbeBuilder().containerFormat(Optional.of(MPEG_TS)).keyframes(keyframes));

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).isEmpty();
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .hasValue(Duration.ofMillis(599_500));
  }

  private static Stream<KeyframeKnowledge> keyframesThatAreNotKnown() {
    return Stream.of(
        new KeyframeKnowledge.PacketScanRequired(KeyframePacketScanReason.NO_CONTAINER_INDEX),
        new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.PACKET_SCAN_FAILED),
        new KeyframeKnowledge.NotReported());
  }

  @Test
  @DisplayName(
      "Should bound the seek check by the chosen video's scanned end when an encode is relocated")
  void shouldBoundTheSeekCheckByTheChosenVideosScannedEndWhenAnEncodeIsRelocated() {
    var probe =
        defaultProbeBuilder()
            .keyframes(new KeyframeKnowledge.NotReported())
            .videoPlaybackFacts(
                Optional.of(VideoPlaybackFactsFixture.sdrH264FactsBuilder().streamIndex(3).build()))
            .streams(
                List.of(
                    StreamInfo.builder().index(0).codecType("video").build(),
                    StreamInfo.builder().index(1).codecType("audio").build(),
                    StreamInfo.builder()
                        .index(3)
                        .codecType("video")
                        .endTime(Optional.of(Duration.ofSeconds(7_200)))
                        .build()))
            .scannedEndTimes(
                Map.of(
                    0, Duration.ofSeconds(7_199),
                    1, Duration.ofSeconds(7_100),
                    3, Duration.ofSeconds(7_000).plusNanos(123_456_789)))
            .build();
    var session =
        defaultSessionBuilder()
            .mediaProbe(probe)
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder()
                    .videoSource(probe.videoPlaybackFacts())
                    .build())
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));

    var request = relocatedRequest(session, 100);

    assertThat(request.videoEnd()).hasValue(Duration.ofSeconds(7_000).plusNanos(123_456_789));
  }

  @ParameterizedTest
  @MethodSource("probesWithoutAScannedVideoEnd")
  @DisplayName("Should leave the seek check unbounded when the chosen video has no scanned end")
  void shouldLeaveTheSeekCheckUnboundedWhenTheChosenVideoHasNoScannedEnd(MediaProbe probe) {
    var session = startedEncodedSession(probe.toBuilder());

    var request = relocatedRequest(session, 100);

    assertThat(request.videoEnd()).isEmpty();
  }

  private static Stream<MediaProbe> probesWithoutAScannedVideoEnd() {
    var headerEnd =
        defaultProbeBuilder()
            .streams(
                List.of(
                    StreamInfo.builder()
                        .index(0)
                        .codecType("video")
                        .endTime(Optional.of(Duration.ofSeconds(7_200)))
                        .build()))
            .build();
    return Stream.of(
        headerEnd,
        headerEnd.toBuilder().streamsWithLearnedEnds(Set.of(0)).build(),
        headerEnd.toBuilder().scannedEndTimes(Map.of(1, Duration.ofSeconds(7_000))).build(),
        headerEnd.toBuilder()
            .videoPlaybackFacts(Optional.empty())
            .scannedEndTimes(Map.of(0, Duration.ofSeconds(7_000)))
            .build(),
        headerEnd.toBuilder()
            .streams(List.of())
            .scannedEndTimes(Map.of(0, Duration.ofSeconds(7_000)))
            .build());
  }

  @Test
  @DisplayName("Should omit the scanned video end when an encode starts at segment zero")
  void shouldOmitTheScannedVideoEndWhenAnEncodeStartsAtSegmentZero() {
    startedEncodedSession(probeWithAScannedVideoEnd());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::videoEnd)
        .isEqualTo(Optional.empty());
  }

  @Test
  @DisplayName("Should omit the scanned video end when a relocated attempt copies video")
  void shouldOmitTheScannedVideoEndWhenARelocatedAttemptCopiesVideo() {
    var session = startedCopySession(probeWithAScannedVideoEnd());

    var request = relocatedRequest(session, 100);

    assertThat(request.videoEnd()).isEmpty();
  }

  private static MediaProbe.MediaProbeBuilder probeWithAScannedVideoEnd() {
    return defaultProbeBuilder()
        .streams(List.of(StreamInfo.builder().index(0).codecType("video").build()))
        .scannedEndTimes(Map.of(0, Duration.ofSeconds(7_200)));
  }

  @Test
  @DisplayName(
      "Should send the scanned end of the audio stream that the job names when a relocated encode"
          + " starts")
  void shouldSendTheScannedEndOfTheNamedAudioStreamWhenARelocatedEncodeStarts() {
    var session =
        startedSession(namingAudioStream2(fullTranscodeDecision("h264")), probeWithAudioEnds());

    var request = relocatedRequest(session, 100);

    assertThat(request.audioStreamEnds()).containsExactly(audioStream2End());
  }

  @Test
  @DisplayName(
      "Should send the scanned end of the audio stream that the job names when a copy starts at"
          + " segment zero")
  void shouldSendTheScannedEndOfTheNamedAudioStreamWhenACopyStartsAtSegmentZero() {
    startedSession(namingAudioStream2(remuxDecision()), probeWithAudioEnds());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::audioStreamEnds)
        .isEqualTo(List.of(audioStream2End()));
  }

  @ParameterizedTest
  @MethodSource("probesWithoutAScannedEndOfAudioStream2")
  @DisplayName("Should send no audio stream end when the named audio stream has no scanned end")
  void shouldSendNoAudioStreamEndWhenTheNamedAudioStreamHasNoScannedEnd(MediaProbe probe) {
    var session =
        startedSession(namingAudioStream2(fullTranscodeDecision("h264")), probe.toBuilder());

    var request = relocatedRequest(session, 100);

    assertThat(request.audioStreamEnds()).isEmpty();
  }

  private static Stream<MediaProbe> probesWithoutAScannedEndOfAudioStream2() {
    var headerEnd =
        probeWithAudioEnds()
            .streams(
                List.of(
                    StreamInfo.builder().index(0).codecType("video").build(),
                    StreamInfo.builder().index(1).codecType("audio").build(),
                    StreamInfo.builder()
                        .index(2)
                        .codecType("audio")
                        .endTime(Optional.of(Duration.ofSeconds(3_600)))
                        .build()))
            .scannedEndTimes(Map.of())
            .build();
    return Stream.of(
        headerEnd,
        headerEnd.toBuilder().streamsWithLearnedEnds(Set.of(2)).build(),
        headerEnd.toBuilder()
            .scannedEndTimes(Map.of(0, Duration.ofSeconds(7_200), 1, Duration.ofSeconds(7_100)))
            .build());
  }

  @Test
  @DisplayName(
      "Should send the scanned end of each audio rendition's stream when a session that delivers"
          + " audio renditions starts")
  void
      shouldSendTheScannedEndOfEachAudioRenditionsStreamWhenASessionThatDeliversRenditionsStarts() {
    startedSession(deliveringRenditionsOfStreams1And2(remuxDecision()), probeWithAudioEnds());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::audioStreamEnds)
        .isEqualTo(List.of(new SourceStreamEnd(1, Duration.ofSeconds(7_100)), audioStream2End()));
  }

  @Test
  @DisplayName("Should send no audio stream end when the job names no audio stream")
  void shouldSendNoAudioStreamEndWhenTheJobNamesNoAudioStream() {
    var session = startedSession(fullTranscodeDecision("h264"), probeWithAudioEnds());

    var request = relocatedRequest(session, 100);

    assertThat(request.audioStreamEnds()).isEmpty();
  }

  private static TranscodeDecision namingAudioStream2(TranscodeDecision decision) {
    return decision.toBuilder().audioStreamIndex(OptionalInt.of(2)).build();
  }

  private static TranscodeDecision deliveringRenditionsOfStreams1And2(TranscodeDecision decision) {
    var copy = decision.audioDecision();
    return decision.toBuilder()
        .audioStreamIndex(OptionalInt.of(1))
        .audioDelivery(
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(1)
                .renditions(List.of(new AudioRendition(1, copy), new AudioRendition(2, copy)))
                .replacementAudioTrackStreamIndexes(List.of())
                .build())
        .build();
  }

  private static SourceStreamEnd audioStream2End() {
    return new SourceStreamEnd(2, Duration.ofSeconds(3_600).plusNanos(21_333_333));
  }

  // A keyframe packet scan read the end of video stream 0 and of audio streams 1 and 2.
  private static MediaProbe.MediaProbeBuilder probeWithAudioEnds() {
    return defaultProbeBuilder()
        .streams(
            List.of(
                StreamInfo.builder().index(0).codecType("video").build(),
                StreamInfo.builder().index(1).codecType("audio").build(),
                StreamInfo.builder().index(2).codecType("audio").build()))
        .scannedEndTimes(
            Map.of(
                0, Duration.ofSeconds(7_200),
                1, Duration.ofSeconds(7_100),
                2, audioStream2End().endTime()));
  }

  private StreamSession startedSession(
      TranscodeDecision decision, MediaProbe.MediaProbeBuilder probe) {
    var session =
        defaultSessionBuilder().transcodeDecision(decision).mediaProbe(probe.build()).build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  // The worker keeps the stored keyframe's seek position when the read from it shows a picture by
  // 599.5 s, 0.5 s before segment 100's start.
  @Test
  @DisplayName(
      "Should send the stored keyframe's seek position and the time that its read must show a"
          + " picture by when a relocated attempt encodes a source whose keyframes are known")
  void shouldSendTheStoredSeekPositionAndTheReadTimeWhenARelocatedAttemptEncodesKnownKeyframes() {
    var session = startedEncodedSession(MATROSKA, keyframesDecoding84MillisBeforeTheyPresent());

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).isPresent();
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .hasValue(Duration.ofMillis(599_500));
  }

  @Test
  @DisplayName(
      "Should send no keyframe search time when an encoded attempt of a source whose keyframes are"
          + " not known starts at segment 0")
  void shouldSendNoKeyframeSearchTimeWhenAnEncodedAttemptOfUnknownKeyframesStartsAtSegment0() {
    startedEncodedSession(
        defaultProbeBuilder()
            .containerFormat(Optional.of(MPEG_TS))
            .keyframes(new KeyframeKnowledge.NotReported()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::readFromLastKeyframePresentingAtOrBefore)
        .isEqualTo(Optional.empty());
  }

  // Keyframes every 6 s present on the grid and decode 84 ms earlier, as B-frames make them do. The
  // first keyframe decodes at -84 ms.
  private static List<KeyframePosition> keyframesDecoding84MillisBeforeTheyPresent() {
    return LongStream.iterate(0, time -> time <= 7_200_000, time -> time + 6_000)
        .mapToObj(time -> new KeyframePosition(time, time - 84))
        .toList();
  }

  private static List<KeyframePosition> keyframesPresentingAt(long... millis) {
    return LongStream.of(millis).mapToObj(time -> new KeyframePosition(time, time)).toList();
  }

  // Keyframes that present and decode at these ticks of a 1/timeBaseDenominator s time base.
  private static KeyframeKnowledge.Known keyframesOnTimeBase(
      int timeBaseDenominator, long... ticks) {
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(timeBaseDenominator)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(
                LongStream.of(ticks).mapToObj(time -> new KeyframePosition(time, time)).toList())
            .build());
  }

  private StreamSession startedEncodedSession(
      String containerFormat, List<KeyframePosition> keyframes) {
    return startedEncodedSession(
        defaultProbeBuilder()
            .containerFormat(Optional.of(containerFormat))
            .keyframes(knownKeyframes(keyframes)));
  }

  private StreamSession startedEncodedSession(MediaProbe.MediaProbeBuilder probe) {
    var session =
        defaultSessionBuilder()
            .transcodeDecision(fullTranscodeDecision("h264"))
            .mediaProbe(probe.build())
            .build();
    lifecycle.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private TranscodeRequest relocatedRequest(StreamSession session, int segmentIndex) {
    recoverAt(
        session.getStreamSessionId(),
        StreamSession.defaultVariant(),
        "segment" + segmentIndex + ".m4s");
    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(segmentIndex);
    return request;
  }

  private TranscodeRequest replacementRequest(StreamSession session, int segmentIndex) {
    transcodeExecutor.markDead(session.getStreamSessionId());
    recover(
        earliestArrivingSegmentRequestBuilder()
            .registration(session.getRegistration())
            .segmentName("segment" + segmentIndex + ".m4s")
            .build());
    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(segmentIndex);
    return request;
  }

  // Segment 100 starts at 600 s. The keyframe that presents at 600 s lies inside the half second
  // before that start, so the attempt reads from the keyframe that presents at 594 s.
  @ParameterizedTest
  @CsvSource({"'" + MP4 + "', 594000", "'" + MATROSKA + "', 593916", "'" + MPEG_TS + "', 593916"})
  @DisplayName(
      "Should seek a relocated encoded attempt by the time that its container's demuxer seeks by")
  void shouldSeekARelocatedEncodedAttemptByTheTimeThatItsContainersDemuxerSeeksBy(
      String containerFormat, long expectedMillis) {
    var session =
        startedEncodedSession(containerFormat, keyframesDecoding84MillisBeforeTheyPresent());

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(expectedMillis));
  }

  // Segment 2 starts at 12 s, so the replacement reads from the keyframe that presents at 6 s.
  @Test
  @DisplayName("Should seek a replacement encoded attempt to its keyframe's decode time")
  void shouldSeekAReplacementEncodedAttemptToItsKeyframesDecodeTime() {
    var session = startedEncodedSession(MATROSKA, keyframesDecoding84MillisBeforeTheyPresent());

    var request = replacementRequest(session, 2);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(5_916));
  }

  @Test
  @DisplayName(
      "Should seek an encoded attempt to a keyframe that presents exactly half a second before its segment")
  void shouldSeekAnEncodedAttemptToAKeyframeThatPresentsExactlyHalfASecondBeforeItsSegment() {
    var session =
        startedEncodedSession(MATROSKA, keyframesPresentingAt(0, 599_000, 599_500, 599_501));

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(599_500));
  }

  // On a 1/2,000,000,000 time base, 1,199,000,000,001 ticks are 599.5000000005 s, half a
  // nanosecond less than half a second before segment 100 starts at 600 s.
  @Test
  @DisplayName(
      "Should skip a keyframe for an encoded attempt when it presents a fraction of a nanosecond inside the half second before its segment")
  void
      shouldSkipAKeyframeForAnEncodedAttemptWhenItPresentsAFractionOfANanosecondInsideTheHalfSecondBeforeItsSegment() {
    var session =
        startedEncodedSession(
            defaultProbeBuilder()
                .containerFormat(Optional.of(MATROSKA))
                .keyframes(
                    keyframesOnTimeBase(2_000_000_000, 0, 1_188_000_000_000L, 1_199_000_000_001L)));

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofSeconds(594));
  }

  // On a 1/24000 time base, 14,256,001 ticks are 594.0000416666... s. A position rounded down
  // would lie before the keyframe, and the demuxer would land on the keyframe before it.
  @Test
  @DisplayName(
      "Should round an encoded attempt's keyframe position up when the time base divides no nanosecond")
  void shouldRoundAnEncodedAttemptsKeyframePositionUpWhenTheTimeBaseDividesNoNanosecond() {
    var session =
        startedEncodedSession(
            defaultProbeBuilder()
                .containerFormat(Optional.of(MP4))
                .keyframes(keyframesOnTimeBase(24_000, 0, 14_256_001, 14_400_001)));

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofNanos(594_000_041_667L));
  }

  @Test
  @DisplayName("Should start an encoded attempt at segment 0 without a keyframe seek")
  void shouldStartAnEncodedAttemptAtSegment0WithoutAKeyframeSeek() {
    startedEncodedSession(MATROSKA, keyframesDecoding84MillisBeforeTheyPresent());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::keyframeSeekPosition)
        .isEqualTo(Optional.empty());
  }

  // Segment 1 starts at 6 s. The keyframe that presents at 0 s decodes at -84 ms.
  @Test
  @DisplayName(
      "Should read an encoded attempt from the source's start when its keyframe decodes before zero")
  void shouldReadAnEncodedAttemptFromTheSourcesStartWhenItsKeyframeDecodesBeforeZero() {
    var session = startedEncodedSession(MATROSKA, keyframesDecoding84MillisBeforeTheyPresent());

    var request = replacementRequest(session, 1);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ZERO);
  }

  // The video starts at 6 s, so no keyframe presents in the half second before segment 1 starts.
  @Test
  @DisplayName(
      "Should read an encoded attempt from the source's start when no keyframe presents before its segment")
  void shouldReadAnEncodedAttemptFromTheSourcesStartWhenNoKeyframePresentsBeforeItsSegment() {
    var session = startedEncodedSession(MPEG_TS, keyframesPresentingAt(6_000, 12_000, 18_000));

    var request = replacementRequest(session, 1);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ZERO);
  }

  @Test
  @DisplayName(
      "Should keep seeking a relocated copy attempt in an MP4 source to its segment's keyframe decode time")
  void shouldKeepSeekingARelocatedCopyAttemptInAnMp4SourceToItsSegmentsKeyframeDecodeTime() {
    var session =
        startedCopySession(
            defaultProbeBuilder()
                .containerFormat(Optional.of(MP4))
                .keyframes(knownKeyframes(keyframesDecoding84MillisBeforeTheyPresent())));

    var request = relocatedRequest(session, 100);

    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(599_916));
  }
}
