package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.abrSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultVariantBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.sessionWithDurationBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264NotKeyframeVerified;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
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
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.exceptions.TranscodeLimitReachedException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.LongStream;
import java.util.stream.Stream;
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

  // Where the job attempts' uploads come from; seek priority sends no hold-back in these tests.
  private static final ExecutionTargetId DEPARTED_WORKER = new ExecutionTargetId("departed-worker");

  private static final ExecutionTargetId LIBX264_WORKER = new ExecutionTargetId("libx264-worker");
  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");
  private static final ExecutionTargetId UNVERIFIED_LIBX264_WORKER =
      new ExecutionTargetId("unverified-libx264-worker");
  private static final String MP4 = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final String MATROSKA = "matroska,webm";
  private static final String MPEG_TS = "mpegts";

  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private MutableClock clock;
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final AuthenticatedIdentity serverAdmin = accountScopedBuilder().build();
  private ServerSettingsService serverSettings;
  private SimpleMeterRegistry meters;

  @BeforeEach
  void setUp() {
    clock = new MutableClock();
    serverSettings =
        new ServerSettingsService(
            new FakeAuthorizationService(serverAdmin), new FakeServerSettingsRepository());
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .meterRegistry(meters)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .maxConcurrentTranscodes(3)
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .sessionTimeout(Duration.ofSeconds(60))
                    .build())
            .clock(clock)
            .runtimeRegistry(runtimeRegistry)
            .serverSettings(serverSettings)
            .eventPublisher(events)
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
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
    lifecycle.registerHls(session);
    var playlists = new HlsPlaylistService(StreamingProperties.builder().build());

    lifecycle.startFirstListedVariant(session);
    var playlist = playlists.generateMultivariantPlaylist(session, "test-token");
    var requests = transcodeExecutor.getStartedRequests();

    assertThat(requests).hasSize(1);
    SoftAssertions.assertSoftly(
        softly -> {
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

    assertThatThrownBy(() -> lifecycle.startFirstListedVariant(session))
        .isInstanceOf(SessionNotFoundException.class);
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private StreamSession startedSession() {
    var session = defaultSessionBuilder().build();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  private void storeDefaultSegments(StreamSession session, int firstSegment, int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      segmentStore.addSegment(session.getSessionId(), "segment" + index + ".m4s", new byte[] {1});
    }
  }

  // Stores the media segments as uploads of the variant's running job attempt do, which credits
  // them to that job attempt.
  private void publishDefaultSegments(StreamSession session, int firstSegment, int lastSegment) {
    storeDefaultSegments(session, firstSegment, lastSegment);
    var attemptId = session.getHandle().orElseThrow().attemptId();
    for (var index = firstSegment; index <= lastSegment; index++) {
      publications.onMediaSegmentPublished(published(session, attemptId, index));
    }
  }

  // An upload comes from the worker that runs the variant, or from one that no longer runs it.
  private MediaSegmentPublishedEvent published(StreamSession session, UUID attemptId, int index) {
    var uploader =
        transcodeExecutor
            .runningExecutionTarget(session.getSessionId(), StreamSession.defaultVariant())
            .orElse(DEPARTED_WORKER);
    return MediaSegmentPublishedEvent.builder()
        .streamSessionId(session.getSessionId())
        .jobAttemptId(attemptId)
        .variantLabel(StreamSession.defaultVariant())
        .segmentIndex(index)
        .executionTarget(uploader)
        .build();
  }

  private StreamSession startedLadderSession() {
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  private StreamSession midTimelineSession() {
    var session = defaultSessionBuilder().build();
    lifecycle.registerHls(session);
    session.setCurrentSegment(900);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  private void suspendHandle(StreamSession session) {
    session.setHandle(mintHandle(1L, TranscodeStatus.SUSPENDED));
    transcodeExecutor.markDead(session.getSessionId());
  }

  @Test
  @DisplayName("Should keep previously transcoded segments when relocating")
  void shouldKeepPreviouslyTranscodedSegmentsWhenRelocating() {
    var session = startedSession();
    segmentStore.addSegment(session.getSessionId(), "segment0.m4s", new byte[] {1});
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // Segments are addressed on the absolute timeline, so earlier segments stay valid.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
    assertThat(StoredSegments.bytes(segmentStore, session.getSessionId(), "segment0.m4s"))
        .containsExactly(1);
  }

  @Test
  @DisplayName("Should not restart FFmpeg when session is actively transcoding")
  void shouldNotRestartFfmpegWhenSessionIsActivelyTranscoding() {
    var session = startedSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  @Test
  @DisplayName("Should not restart FFmpeg when segment already exists on disk")
  void shouldNotRestartFfmpegWhenSegmentAlreadyExistsOnDisk() {
    var session = startedSession();
    suspendHandle(session);
    segmentStore.addSegment(session.getSessionId(), "segment5.m4s", new byte[] {0x47});

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  @Test
  @DisplayName("Should not throw when positioning nonexistent session")
  void shouldNotThrowWhenPositioningNonexistentSession() {
    assertThatNoException()
        .isThrownBy(
            () ->
                lifecycle.ensurePositioned(
                    UUID.randomUUID(), StreamSession.defaultVariant(), "segment0.m4s"));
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

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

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

    lifecycle.ensurePositioned(session.getSessionId(), StreamSession.defaultVariant(), segmentName);

    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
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

    lifecycle.ensurePositioned(session.getSessionId(), StreamSession.defaultVariant(), "init.mp4");

    // init.mp4 carries no index; it must never be read as segment 0 and drag the run to the top.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  @Test
  @DisplayName("Should resume a mid-timeline session at its own start when an init is requested")
  void shouldResumeMidTimelineSessionAtItsOwnStartWhenInitIsRequested() {
    var session = midTimelineSession();
    session.setHandle(session.getHandle().orElseThrow().withStatus(TranscodeStatus.SUSPENDED));
    transcodeExecutor.markDead(session.getSessionId());

    lifecycle.ensurePositioned(session.getSessionId(), StreamSession.defaultVariant(), "init.mp4");

    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isEqualTo(900);
    assertThat(session.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(900);
  }

  @Test
  @DisplayName("Should resume at beginning when segment name has no index")
  void shouldResumeAtBeginningWhenSegmentNameHasNoIndex() {
    var session = startedSession();
    suspendHandle(session);

    lifecycle.ensurePositioned(session.getSessionId(), StreamSession.defaultVariant(), "init.mp4");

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
    lifecycle.suspend(session.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(session.getSessionId(), "480p", "480p/segment5.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            resumed -> {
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

    lifecycle.ensurePositioned(session.getSessionId(), "480p", "480p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            relocated -> {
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
    lifecycle.ensurePositioned(session.getSessionId(), "480p", "480p/segment100.m4s");
    var paddingAttempt = session.getVariantHandle("480p").orElseThrow().attemptId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(session.getSessionId(), "480p", "480p/segment110.m4s");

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

    lifecycle.ensurePositioned(session.getSessionId(), "480p", "480p/segment30.m4s");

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

    lifecycle.prepareRequestedVariant(session.getSessionId(), "720p", "720p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            started -> {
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
    var sessionId = session.getSessionId();
    lifecycle.settleCompletedJobAttempt(
        completionEndingEarly(session, StreamSession.defaultVariant(), 40));
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    for (var index = 40; index < 100; index++) {
      segmentStore.addSegment(sessionId, SegmentNames.mediaSegmentName(index), new byte[] {1});
    }

    var request =
        earliestArrivingSegmentRequestBuilder()
            .sessionId(sessionId)
            .segmentName("segment100.m4s")
            .build();
    lifecycle.recover(request);
    clock.advance(Duration.ofSeconds(16));
    lifecycle.recover(request);
    clock.advance(Duration.ofSeconds(60));

    assertThat(lifecycle.recover(request)).isEqualTo(RecoveryResult.EXHAUSTED);
    assertThat(transcodeExecutor.getStartedRequests().getLast().startSequenceNumber())
        .isEqualTo(40);
  }

  private static CompletedJobAttempt completionEndingEarly(
      StreamSession session, String variantLabel, int lastSegmentWithSourceMedia) {
    return CompletedJobAttempt.builder()
        .streamSessionId(session.getSessionId())
        .jobAttemptId(session.getVariantHandle(variantLabel).orElseThrow().attemptId())
        .variantLabel(variantLabel)
        .sourceEndedEarly(Optional.of(new SourceEndedEarly(lastSegmentWithSourceMedia, List.of())))
        .build();
  }

  @Test
  @DisplayName("Should start nothing when positioning a variant that has no job attempt")
  void shouldStartNothingWhenPositioningAVariantThatHasNoJobAttempt() {
    var session = startedLadderSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(session.getSessionId(), "720p", "720p/segment100.m4s");

    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.getVariantHandle("720p")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start nothing on demand when the requested media segment lies past the advertised timeline")
  void shouldStartNothingOnDemandWhenTheRequestedMediaSegmentLiesPastTheAdvertisedTimeline() {
    var session =
        defaultLadderSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofSeconds(60)).build())
            .build();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(session.getSessionId(), "720p", "720p/segment10.m4s");

    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.getVariantHandle("720p")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start a remux stream session's variant on demand when transcodes fill the transcode limit")
  void shouldStartARemuxStreamSessionsVariantOnDemandWhenTranscodesFillTheTranscodeLimit() {
    startedLadderSession();
    startedLadderSession();
    startedLadderSession();
    var remuxSession = defaultSessionBuilder().build();
    lifecycle.registerHls(remuxSession);

    lifecycle.prepareRequestedVariant(
        remuxSession.getSessionId(), StreamSession.defaultVariant(), "segment4.m4s");

    assertThat(transcodeExecutor.getStartedRequests().getLast().startSequenceNumber()).isEqualTo(4);
    assertThat(remuxSession.getVariantHandle(StreamSession.defaultVariant())).isPresent();
  }

  @Test
  @DisplayName(
      "Should stop no video variant when a media segment of a variant that the player has since left is delivered")
  void shouldStopNoVideoVariantWhenAMediaSegmentOfAVariantThatThePlayerHasSinceLeftIsDelivered() {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var played = lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");

    lifecycle.completeVariantSwitch(played);

    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // The produced range describes the requested variant, so subscribers learn of a switch even when
  // the new variant's media segments are already stored and no producer starts.
  @Test
  @DisplayName(
      "Should announce a change of the requested variant when a media-segment request names another"
          + " variant than the newest request")
  void shouldAnnounceAChangeOfTheRequestedVariantWhenAMediaSegmentRequestNamesAnotherVariant() {
    var sessionId = startedLadderSession().getSessionId();

    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");

    var changed = new RequestedVariantChangedEvent(sessionId);
    assertThat(events.getEventsOfType(RequestedVariantChangedEvent.class))
        .containsExactly(changed, changed);
  }

  @Test
  @DisplayName(
      "Should announce no change of the requested variant when a request keeps the variant or asks"
          + " for another variant's initialization segment")
  void shouldAnnounceNoChangeOfTheRequestedVariantWhenARequestKeepsItOrAsksForAnInitSegment() {
    var sessionId = startedLadderSession().getSessionId();
    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    events.clear();

    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment1.m4s");
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/init.mp4");

    assertThat(events.getEventsOfType(RequestedVariantChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should stop only the stream session's own variant that the player leaves when the transcode limit leaves no room for the switched variant")
  void
      shouldStopOnlyTheStreamSessionsOwnVariantThatThePlayerLeavesWhenTheTranscodeLimitLeavesNoRoomForTheSwitchedVariant() {
    var others = List.of(startedLadderSession(), startedLadderSession());
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var played = lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);

    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/init.mp4");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");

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
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getSessionId();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var played = lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    var switchedUp = lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");
    lifecycle.completeVariantSwitch(switchedUp);
    startedLadderSession();

    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment2.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(sessionId, "1080p")).contains(NVENC_WORKER);
  }

  @Test
  @DisplayName(
      "Should stop the stream session's own left variant to start the switched variant when the transcode limit still counts the left variant's ended job attempt")
  void
      shouldStopTheStreamSessionsOwnLeftVariantToStartTheSwitchedVariantWhenTheTranscodeLimitStillCountsTheLeftVariantsEndedJobAttempt() {
    var limited = lifecycleWith(new MutexFactory<>(), 1);
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getSessionId();
    limited.registerHls(session);
    limited.startFirstListedVariant(session);
    limited.completeVariantSwitch(
        limited.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s"));
    transcodeExecutor.endAfterNextLivenessCheck(sessionId, "480p");

    limited.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.isRunning(sessionId, "1080p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start nothing when the transcode limit leaves no place for a stream session's first-listed variant")
  void shouldStartNothingWhenTheTranscodeLimitLeavesNoPlaceForAStreamSessionsFirstListedVariant() {
    var limited = lifecycleWith(new MutexFactory<>(), 1);
    var running = defaultLadderSessionBuilder().build();
    limited.registerHls(running);
    limited.startFirstListedVariant(running);
    var refused = defaultLadderSessionBuilder().build();
    limited.registerHls(refused);

    assertThatThrownBy(() -> limited.startFirstListedVariant(refused))
        .isInstanceOf(TranscodeLimitReachedException.class);

    assertThat(refused.getVariantHandles()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::sessionId)
        .containsExactly(running.getSessionId());
  }

  private ProducerLifecycleService lifecycleWith(
      MutexFactory<UUID> sessionMutex, int maxConcurrentTranscodes) {
    return StreamingRigFixture.streamingRigBuilder()
        .transcodeExecutor(transcodeExecutor)
        .segmentStore(segmentStore)
        .properties(
            StreamingProperties.builder()
                .maxConcurrentTranscodes(maxConcurrentTranscodes)
                .targetSegmentDuration(Duration.ofSeconds(6))
                .sessionTimeout(Duration.ofSeconds(60))
                .build())
        .clock(clock)
        .runtimeRegistry(runtimeRegistry)
        .serverSettings(serverSettings)
        .sessionMutex(sessionMutex)
        .build()
        .lifecycle();
  }

  // Plays 480p, then requests 1080p, so the stream session keeps 480p as its left variant beside
  // the running 1080p.
  private StreamSession switchingLadderSession(ProducerLifecycleService lifecycle) {
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getSessionId();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var played = lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s");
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
    var parkingLifecycle = lifecycleWith(sessionMutex, 4);
    var first = switchingLadderSession(parkingLifecycle);
    var second = switchingLadderSession(parkingLifecycle);
    assertThat(parkingLifecycle.freeConfiguredTranscodeSlots()).isZero();
    var stoppedBefore = transcodeExecutor.getStoppedVariants().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var firstLooks =
          executor.submit(
              () ->
                  sessionMutex.parkAfterTakingAnotherMutex(
                      () ->
                          parkingLifecycle.stopLeftVariantOfAnotherStreamSession(
                              first.getSessionId(), first.getTranscodeDecision())));
      var secondLooks =
          executor.submit(
              () ->
                  sessionMutex.parkAfterTakingAnotherMutex(
                      () ->
                          parkingLifecycle.stopLeftVariantOfAnotherStreamSession(
                              second.getSessionId(), second.getTranscodeDecision())));
      sessionMutex.awaitParked();
      sessionMutex.release();

      firstLooks.get(2, TimeUnit.SECONDS);
      secondLooks.get(2, TimeUnit.SECONDS);
    }

    var stopped = transcodeExecutor.getStoppedVariants();
    assertThat(stopped.subList(stoppedBefore, stopped.size()))
        .containsExactlyInAnyOrder(first.getSessionId() + "/480p", second.getSessionId() + "/480p");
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
    lifecycle.registerHls(session);

    lifecycle.startFirstListedVariant(session);

    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), "480p")).isTrue();
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName("Should free both slots when a worker becomes eligible under the transcode limit")
  void shouldFreeBothSlotsWhenAWorkerBecomesEligibleUnderTheTranscodeLimit() {
    var limited = lifecycleWith(new MutexFactory<>(), 2);
    var switching = switchingLadderSession(limited);
    transcodeExecutor.limitJobSlots(2);
    transcodeExecutor.setExecutionTargets(List.of());
    var session = defaultLadderSessionBuilder().build();
    limited.registerHls(session);

    assertThatThrownBy(() -> limited.startFirstListedVariant(session))
        .isInstanceOf(TranscodeLimitReachedException.class);
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");

    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));
    limited.startFirstListedVariant(session);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), "480p")).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"2, 0", "1, 1"})
  @DisplayName(
      "Should protect a switch from an older seek when it starts immediately or after local reclaim")
  void shouldProtectASwitchFromAnOlderSeekWhenItStartsImmediatelyOrAfterLocalReclaim(
      int slots, int refusals) {
    var session = startedLadderSession();
    var id = session.getSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(id, "480p", "480p/segment0.m4s"));
    transcodeExecutor.limitJobSlots(slots);

    lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment1.m4s");

    assertThat(transcodeExecutor.jobSlotRefusals()).isEqualTo(refusals);
    assertSwitchPositionProtected(session);
  }

  @Test
  @DisplayName(
      "Should reclaim from the newly eligible worker and protect the retried switch when workers change during dispatch")
  void
      shouldReclaimFromTheNewlyEligibleWorkerAndProtectTheRetriedSwitchWhenWorkersChangeDuringDispatch() {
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
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);
    transcodeExecutor.setExecutionTargets(List.of(DEPARTED_WORKER));
    transcodeExecutor.limitJobSlots(2);

    lifecycle.prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/segment1.m4s");

    assertThat(donor.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThat(transcodeExecutor.runningExecutionTarget(session.getSessionId(), "1080p"))
        .contains(ExecutionTargetId.LOCAL);
    assertSwitchPositionProtected(session);
  }

  private void assertSwitchPositionProtected(StreamSession session) {
    var older =
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
            .variantLabel("1080p")
            .segmentName("1080p/segment0.m4s")
            .build();
    assertThat(lifecycle.recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);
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
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);

    lifecycle.prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/segment100.m4s");

    assertThat(donor.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    assertThat(session.getVariantHandles()).isEmpty();
    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
  }

  @Test
  @DisplayName(
      "Should leave a newer request in control when it arrives during another session's reclaim")
  void shouldLeaveANewerRequestInControlWhenItArrivesDuringAnotherSessionsReclaim()
      throws Exception {
    var mutexes = new ParkingMutexFactory(1);
    lifecycle = lifecycleWith(mutexes, 3);
    var donor = switchingLadderSession(lifecycle);
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);
    var id = session.getSessionId();
    segmentStore.addSegment(id, "480p/segment2.m4s", new byte[] {2});
    transcodeExecutor.limitJobSlots(2);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var older =
          executor.submit(
              () ->
                  mutexes.parkAfterTakingAnotherMutex(
                      () -> lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment1.m4s")));
      try {
        mutexes.awaitParked();
        executor
            .submit(() -> lifecycle.prepareRequestedVariant(id, "480p", "480p/segment2.m4s"))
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
    lifecycle = lifecycleWith(new MutexFactory<>(), 10);
    var donors = List.of(switchingLadderSession(lifecycle), switchingLadderSession(lifecycle));
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);
    transcodeExecutor.limitJobSlots(0);

    lifecycle.prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/segment1.m4s");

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
          public TranscodeHandle start(TranscodeRequest request, ExecutionTargetId target) {
            if (target.equals(DEPARTED_WORKER)) {
              setExecutionTargets(List.of(ExecutionTargetId.LOCAL));
              throw new TranscodeException("Worker left during dispatch");
            }

            return super.start(request, target);
          }

          @Override
          public void stopVariant(UUID sessionId, String label, UUID attemptId) {
            super.stopVariant(sessionId, label, attemptId);
            setExecutionTargets(List.of(LIBX264_WORKER, ExecutionTargetId.LOCAL));
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var switching = switchingLadderSession(lifecycle);
    var recovering = startedLadderSession().getSessionId();
    var request = lifecycle.prepareRequestedVariant(recovering, "480p", "480p/segment1.m4s");
    transcodeExecutor.markDead(recovering, "480p");
    transcodeExecutor.limitJobSlots(2);
    transcodeExecutor.setExecutionTargets(List.of(DEPARTED_WORKER));

    lifecycle.recover(request);

    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(recovering, "480p"))
        .contains(LIBX264_WORKER);
  }

  @Test
  @DisplayName(
      "Should reclaim at most one other session's left variant when the replacement still finds no worker slot")
  void shouldReclaimAtMostOneOtherSessionsLeftVariantWhenTheReplacementStillFindsNoWorkerSlot() {
    lifecycle = lifecycleWith(new MutexFactory<>(), 10);
    var firstSwitch = switchingLadderSession(lifecycle);
    var secondSwitch = switchingLadderSession(lifecycle);
    var recovering = startedLadderSession().getSessionId();
    var request = lifecycle.prepareRequestedVariant(recovering, "480p", "480p/segment1.m4s");
    transcodeExecutor.markDead(recovering, "480p");
    transcodeExecutor.limitJobSlots(0);

    assertThat(lifecycle.recover(request)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(transcodeExecutor.jobSlotRefusals()).isEqualTo(2);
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
    var sessionMutex = new MutexFactory<UUID>();
    var guardedLifecycle = lifecycleWith(sessionMutex, 3);
    var session = switchingLadderSession(guardedLifecycle);
    var sessionId = session.getSessionId();
    var held = sessionMutex.getMutex(sessionId);
    var requestingId = UUID.randomUUID();
    var decision = session.getTranscodeDecision();

    held.lock();
    try {
      assertThatThrownBy(
              () -> guardedLifecycle.stopLeftVariantOfAnotherStreamSession(requestingId, decision))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      held.unlock();
    }

    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  /**
   * Parks each registered thread right after it takes a stream session mutex that it tried to take
   * without waiting, until the test releases every parked thread.
   */
  private static final class ParkingMutexFactory extends MutexFactory<UUID> {

    private final Map<UUID, ReentrantLock> mutexes = new ConcurrentHashMap<>();
    private final Set<Thread> parkingThreads = ConcurrentHashMap.newKeySet();
    private final CountDownLatch parked;
    private final CountDownLatch released = new CountDownLatch(1);

    private ParkingMutexFactory(int parkedThreads) {
      parked = new CountDownLatch(parkedThreads);
    }

    @Override
    public ReentrantLock getMutex(UUID sessionId) {
      return mutexes.computeIfAbsent(sessionId, _ -> new ParkingLock());
    }

    @Override
    public boolean isAnyMutexHeldByCurrentThread() {
      return mutexes.values().stream().anyMatch(ReentrantLock::isHeldByCurrentThread);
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
      "Should start nothing when positioning a variant that the stream session does not offer")
  void shouldStartNothingWhenPositioningAVariantThatTheStreamSessionDoesNotOffer() {
    var session = startedLadderSession();
    lifecycle.suspend(session.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(session.getSessionId(), "2160p", "2160p/segment5.m4s");

    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(session.isSuspended()).isTrue();
  }

  @Test
  @DisplayName(
      "Should relocate the transcode when the requested segment is behind the encoder start")
  void shouldRelocateTheTranscodeWhenTheRequestedSegmentIsBehindTheEncoderStart() {
    var session = startedSession();
    // Move the encoder forward first: segment50 is far ahead of fresh output.
    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment50.m4s");

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment10.m4s");

    // The encoder started at segment50 and will never produce segment10.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(3);
    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isEqualTo(10);
  }

  @Test
  @DisplayName("Should relocate the transcode when the requested segment is far ahead of progress")
  void shouldRelocateTheTranscodeWhenTheRequestedSegmentIsFarAheadOfProgress() {
    var session = startedSession();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // Nothing near segment100 has been produced; waiting would stall the player.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(2);
    var lastRequest = transcodeExecutor.getStartedRequests().getLast();
    assertThat(lastRequest.startSequenceNumber()).isEqualTo(100);
  }

  @Test
  @DisplayName(
      "Should keep a newer request's position when an older request relocates the variant, so"
          + " seek priority credits no media the viewer passed")
  void shouldKeepANewerRequestsPositionWhenAnOlderRequestRelocatesTheVariant() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    var relocated = startedSession();
    var sessionId = relocated.getSessionId();
    storeDefaultSegments(relocated, 21, 31);
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    lifecycle.prepareRequestedVariant(sessionId, StreamSession.defaultVariant(), "segment30.m4s");
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    publishDefaultSegments(relocated, 20, 31);
    lifecycle.segmentDelivered(older);
    publishDefaultSegments(relocated, 32, 32);
    var seeking = startedSession();

    lifecycle.ensurePositioned(
        seeking.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should count each job attempt that a yield to a seek newly names, not one that a later"
          + " yield names again")
  void shouldCountEachJobAttemptThatAYieldNewlyNamesWhenALaterYieldNamesItAgain() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    lifecycle.ensurePositioned(
        startedSession().getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");
    var secondSteady = startedSession();
    publishDefaultSegments(secondSteady, 1, 9);
    lifecycle.prepareRequestedVariant(
        secondSteady.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");

    lifecycle.ensurePositioned(
        startedSession().getSessionId(), StreamSession.defaultVariant(), "segment200.m4s");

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
        steady.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    var relocated = startedSession();
    var sessionId = relocated.getSessionId();
    storeDefaultSegments(relocated, 21, 31);
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    lifecycle.prepareRequestedVariant(sessionId, StreamSession.defaultVariant(), "segment31.m4s");
    lifecycle.prepareRequestedVariant(sessionId, StreamSession.defaultVariant(), "segment25.m4s");
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    publishDefaultSegments(relocated, 20, 31);
    lifecycle.segmentDelivered(older);
    publishDefaultSegments(relocated, 32, 32);
    var seeking = startedSession();

    lifecycle.ensurePositioned(
        seeking.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should never credit a job attempt with media that an earlier job attempt's upload stored"
          + " after it started")
  void shouldNeverCreditAJobAttemptWithMediaThatAnEarlierJobAttemptsUploadStoredAfterItStarted() {
    var steady = startedSession();
    publishDefaultSegments(steady, 1, 9);
    lifecycle.prepareRequestedVariant(
        steady.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    var replaced = startedSession();
    var sessionId = replaced.getSessionId();
    var earlierAttempt = replaced.getHandle().orElseThrow().attemptId();
    publishDefaultSegments(replaced, 21, 40);
    var seek =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment20.m4s");
    publishDefaultSegments(replaced, 20, 20);
    lifecycle.segmentDelivered(seek);
    storeDefaultSegments(replaced, 41, 41);
    publications.onMediaSegmentPublished(published(replaced, earlierAttempt, 41));
    var seeking = startedSession();

    lifecycle.ensurePositioned(
        seeking.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(replaced.getHandle().orElseThrow().attemptId()).isNotEqualTo(earlierAttempt);
    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName("Should wait when the requested segment is near the encoder start")
  void shouldWaitWhenTheRequestedSegmentIsNearTheEncoderStart() {
    var session = startedSession();
    var attemptBefore = session.getHandle().orElseThrow().attemptId();
    var requestsBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment2.m4s");

    // The encoder started at segment0 and will reach segment2 shortly.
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

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    // The running job attempt stored segment96, so the encoder is close behind the request.
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(requestsBefore);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptBefore);
  }

  // The job attempt at segment 90 has stored segments 90 to 96. Segment 97, one relocation gap
  // before the request, is a segment of the earlier job attempt at segment 96.
  @Test
  @DisplayName(
      "Should relocate when only an earlier job attempt stored the media segment one relocation gap"
          + " before the request")
  void
      shouldRelocateWhenOnlyAnEarlierJobAttemptStoredTheMediaSegmentOneRelocationGapBeforeTheRequest() {
    var session = startedSession();
    var sessionId = session.getSessionId();
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment96.m4s");
    publishDefaultSegments(session, 96, 100);
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment90.m4s");
    publishDefaultSegments(session, 90, 96);

    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 96, 90, 101);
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
    var sessionId = session.getSessionId();
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment96.m4s");
    publishDefaultSegments(session, 96, 100);
    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment90.m4s");
    publishDefaultSegments(session, 90, 97);

    lifecycle.ensurePositioned(sessionId, StreamSession.defaultVariant(), "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 96, 90);
  }

  @Test
  @DisplayName("Should not relocate when the requested segment already exists")
  void shouldNotRelocateWhenTheRequestedSegmentAlreadyExists() {
    var session = startedSession();
    segmentStore.addSegment(session.getSessionId(), "segment10.m4s", new byte[] {1});
    var requestsBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment10.m4s");

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(requestsBefore);
  }

  @Test
  @DisplayName("Should stop producers and mark active handles suspended when suspending")
  void shouldStopProducersAndMarkActiveHandlesSuspendedWhenSuspending() {
    var session = startedSession();

    lifecycle.suspend(session.getSessionId());

    assertThat(transcodeExecutor.getStopped()).contains(session.getSessionId());
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  @Test
  @DisplayName("Should not resurrect a destroyed session when suspending it")
  void shouldNotResurrectDestroyedSessionWhenSuspending() {
    var session = startedSession();
    var sessionId = session.getSessionId();
    lifecycle.removeSession(sessionId);

    // The reaper iterates a snapshot, so it can still hold a reference to a destroyed session.
    lifecycle.suspend(session.getSessionId());

    assertThat(runtimeRegistry.findById(sessionId)).isEmpty();
  }

  @Test
  @DisplayName("Should preserve the attempt identity when suspending an active handle")
  void shouldPreserveTheAttemptIdentityWhenSuspendingAnActiveHandle() {
    var session = startedSession();
    var attemptId = session.getHandle().orElseThrow().attemptId();

    lifecycle.suspend(session.getSessionId());

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptId);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  private RecoveryResult recover(StreamSession session) {
    return lifecycle.recover(
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
            .segmentName("segment2.m4s")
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
    var id = session.getSessionId();
    if (status == TranscodeStatus.SUSPENDED) {
      lifecycle.suspend(id);
    }

    beforeLookup.add(
        () -> {
          assertThat(lifecycle.removeSession(id)).isTrue();
          lifecycle.stopForDestroy(id);
          lifecycle.forgetRecovery(id);
        });

    assertThat(recover(session)).isEqualTo(RecoveryResult.SESSION_GONE);
    assertThat(runtimeRegistry.findById(id)).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should not resume a variant absent from the registration found after a storage check")
  void shouldNotResumeAVariantAbsentFromTheNewRegistration(boolean recovery) {
    var beforeLookup = beforeStorageCheck();
    var id = startedLadderSession().getSessionId();
    var request = lifecycle.prepareRequestedVariant(id, "480p", "480p/segment2.m4s");
    lifecycle.suspend(id);
    var next = defaultSessionBuilder().sessionId(id).build();
    beforeLookup.add(
        () -> {
          assertThat(lifecycle.removeSession(id)).isTrue();
          lifecycle.stopForDestroy(id);
          suspendHandle(next);
          lifecycle.registerHls(next);
        });

    if (recovery) {
      assertThat(lifecycle.recover(request)).isEqualTo(RecoveryResult.SESSION_GONE);
    } else {
      lifecycle.ensurePositioned(id, request.variantLabel(), request.segmentName());
    }

    assertThat(next.isSuspended()).isTrue();
    assertThat(next.getVariantHandles()).containsOnlyKeys(StreamSession.defaultVariant());
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
  }

  private ArrayDeque<Runnable> beforeStorageCheck() {
    var beforeLookup = new ArrayDeque<Runnable>();
    segmentStore =
        new FakeSegmentStore() {
          @Override
          public boolean segmentExists(UUID sessionId, String name) {
            var change = beforeLookup.poll();
            if (change != null) {
              change.run();
            }

            return super.segmentExists(sessionId, name);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    return beforeLookup;
  }

  @Test
  @DisplayName("Should reject a missing shortage without recording a reclaim")
  void shouldRejectAMissingShortageWithoutRecordingAReclaim() {
    var reclaim = LeftVariantReclaim.allowed();

    assertThatThrownBy(() -> reclaim.tryRequest(null)).isInstanceOf(NullPointerException.class);
    assertThat(reclaim.requested()).isEmpty();
  }

  private enum RollbackPoint {
    LOOKUP,
    TOUCH
  }

  @ParameterizedTest
  @EnumSource(RollbackPoint.class)
  @DisplayName("Should use copy timing when an earlier encode rolls back during a held request")
  void shouldUseCopyTimingWhenAnEarlierEncodeRollsBackDuringAHeldRequest(RollbackPoint point) {
    var pending = new ArrayDeque<RollbackPoint>();
    runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public Optional<StreamSession> findById(UUID id) {
            var found = super.findById(id);
            if (pending.remove(RollbackPoint.LOOKUP)) {
              lifecycle.discardFailedStartup(id);
            }

            return found;
          }

          @Override
          public void touch(UUID id, Instant accessedAt) {
            if (pending.remove(RollbackPoint.TOUCH)) {
              lifecycle.discardFailedStartup(id);
            }

            super.touch(id, accessedAt);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var encode = defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264")).build();
    var id = encode.getSessionId();
    lifecycle.registerHls(encode);
    pending.add(point);
    recover(encode);
    assertThat(runtimeRegistry.findById(id)).isEmpty();

    var copy = defaultSessionBuilder().sessionId(id).build();
    copy.setCurrentSegment(2);
    lifecycle.registerHls(copy);
    lifecycle.startFirstListedVariant(copy);
    assertThat(recover(copy)).isEqualTo(RecoveryResult.WAITING);

    assertThat(copy.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(2);
    assertThat(timeUntilStall(copy)).isEqualTo(Duration.ofSeconds(16));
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
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    return changes;
  }

  @Test
  @DisplayName("Should keep the newly requested encode when a switch overtakes target discovery")
  void shouldKeepTheNewlyRequestedEncodeWhenASwitchOvertakesTargetDiscovery() {
    var changes = onTargetDiscovery();
    var id = startedLadderSession().getSessionId();
    var played = lifecycle.prepareRequestedVariant(id, "480p", "480p/segment0.m4s");
    lifecycle.completeVariantSwitch(played);
    lifecycle.recover(played);
    clock.advance(Duration.ofSeconds(16));
    changes.add(
        () -> {
          lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment1.m4s");
          transcodeExecutor.limitJobSlots(1);
        });

    assertThat(lifecycle.recover(played)).isEqualTo(RecoveryResult.EXHAUSTED);
    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThat(transcodeExecutor.isRunning(id, "1080p")).isTrue();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the donor copy when a media request overtakes initialization recovery")
  void shouldKeepTheDonorCopyWhenAMediaRequestOvertakesInitializationRecovery() {
    var changes = onTargetDiscovery();
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var donor = defaultLadderSessionBuilder().transcodeDecision(remuxDecision()).build();
    lifecycle.registerHls(donor);
    lifecycle.startFirstListedVariant(donor);
    var donorId = donor.getSessionId();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(donorId, "480p", "480p/segment0.m4s"));
    lifecycle.prepareRequestedVariant(donorId, "1080p", "1080p/segment1.m4s");
    var session = startedSession();
    var id = session.getSessionId();
    var label = StreamSession.defaultVariant();
    assertThat(transcodeExecutor.refusedCopyStart(session.getHandle().orElseThrow().attemptId()))
        .contains(ExecutionTargetId.LOCAL);
    var init = lifecycle.prepareRequestedVariant(id, label, "init.mp4");
    changes.add(() -> lifecycle.prepareRequestedVariant(id, label, "segment0.m4s"));

    assertThat(lifecycle.recover(init)).isEqualTo(RecoveryResult.WAITING);
    assertThat(donor.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    assertThat(transcodeExecutor.isRunning(donorId, "480p")).isTrue();
  }

  private Duration timeUntilStall(StreamSession session) {
    return lifecycle.timeUntilStall(session.getSessionId(), StreamSession.defaultVariant());
  }

  @Test
  @DisplayName("Should use copy timing and settle a short copy when only audio is encoded")
  void shouldUseCopyTimingAndSettleAShortCopyWhenOnlyAudioIsEncoded() {
    var decision =
        remuxDecision().toBuilder()
            .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
            .audioDecision(AudioDecision.stereoAac())
            .build();
    var session = defaultSessionBuilder().transcodeDecision(decision).build();
    var label = StreamSession.defaultVariant();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var early = completionEndingEarly(session, label, 30);
    storeDefaultSegments(session, 0, 1);
    var seek = lifecycle.prepareRequestedVariant(session.getSessionId(), label, "segment20.m4s");

    lifecycle.recover(seek);

    assertThat(session.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(20);
    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(16));
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(3);
    assertThat(lifecycle.settleCompletedJobAttempt(early)).isEmpty();
    assertThat(session.getLastSegmentWithSourceMedia()).hasValue(30);
    storeDefaultSegments(session, 20, 21);
    var current = completionEndingEarly(session, label, 21);
    assertThat(lifecycle.settleCompletedJobAttempt(current).orElseThrow().lastMediaSegmentIndex())
        .isEqualTo(21);
    assertThat(lifecycle.settleCompletedJobAttempt(current)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should retain the worker budget when a replacement attempt reports progress without storing video")
  void shouldRetainTheWorkerBudgetWhenAReplacementAttemptReportsProgressWithoutStoringVideo() {
    var session = startedSession();
    var first = session.getHandle().orElseThrow();
    transcodeExecutor.markDead(session.getSessionId());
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
  @DisplayName("Should measure producer lead from the new visit before delayed delivery cleanup")
  void shouldMeasureProducerLeadFromTheNewVisitBeforeDelayedCleanup() {
    var id = startedSession().getSessionId();
    var label = StreamSession.defaultVariant();
    lifecycle.prepareRequestedVariant(id, label, "segment100.m4s");
    assertThat(lifecycle.removeSession(id)).isTrue();
    lifecycle.stopForDestroy(id);

    var next = defaultSessionBuilder().sessionId(id).build();
    lifecycle.registerHls(next);
    lifecycle.startFirstListedVariant(next);
    lifecycle.prepareRequestedVariant(id, label, "segment0.m4s");
    lifecycle.forgetRecovery(id);
    publishDefaultSegments(next, 0, 12);

    var attempt = next.getHandle().orElseThrow().attemptId();
    assertThat(transcodeExecutor.holdBacks())
        .anySatisfy(hold -> assertThat(hold.releaseAfterByJobAttempt()).containsKey(attempt));
  }

  @Test
  @DisplayName("Should preserve the next visit when cleanup of the removed session arrives late")
  void shouldPreserveTheNextVisitWhenCleanupOfTheRemovedSessionArrivesLate() {
    var id = startedLadderSession().getSessionId();
    var old = lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment1.m4s");
    assertThat(lifecycle.removeSession(id)).isTrue();
    lifecycle.stopForDestroy(id);
    assertThat(lifecycle.isRequestedVariant(id, "480p")).isFalse();

    var next = defaultLadderSessionBuilder().sessionId(id).build();
    lifecycle.registerHls(next);
    lifecycle.startFirstListedVariant(next);
    var earlier = lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment2.m4s");
    var seek = lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment40.m4s");
    lifecycle.recover(seek);
    lifecycle.prepareRequestedVariant(id, "480p", "480p/init.mp4");
    clock.advance(Duration.ofSeconds(3));

    lifecycle.forgetRecovery(id);
    lifecycle.completeVariantSwitch(old);

    assertThat(lifecycle.isRequestedVariant(id, "480p")).isFalse();
    assertThat(lifecycle.timeUntilStall(id, "1080p")).isEqualTo(Duration.ofSeconds(19));
    assertThat(lifecycle.recover(earlier)).isEqualTo(RecoveryResult.SUPERSEDED);
    assertThat(next.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should discard prior visits and progress but keep numbering when a stream ID is reused")
  void shouldDiscardPriorVisitsAndProgressButKeepNumberingWhenAStreamIdIsReused() {
    var first = startedLadderSession();
    var id = first.getSessionId();
    var old = lifecycle.prepareRequestedVariant(id, "480p", "480p/segment0.m4s");
    lifecycle.recover(old);
    var attempt = first.getVariantHandle("480p").orElseThrow().attemptId();
    assertThat(lifecycle.removeSession(id)).isTrue();
    lifecycle.stopForDestroy(id);
    lifecycle.forgetRecovery(id);
    clock.advance(Duration.ofMinutes(1));

    var next = defaultLadderSessionBuilder().sessionId(id).build();
    lifecycle.registerHls(next);
    lifecycle.startFirstListedVariant(next);
    lifecycle.restartStallClock(id, "480p", attempt);
    assertThat(lifecycle.timeUntilStall(id, "480p")).isEqualTo(Duration.ofSeconds(16));
    assertThat(lifecycle.isRequestedVariant(id, "1080p")).isTrue();
    var visit = lifecycle.prepareRequestedVariant(id, "480p", "480p/segment1.m4s");
    assertThat(visit.arrival()).isGreaterThan(old.arrival());
    lifecycle.prepareRequestedVariant(id, "1080p", "1080p/init.mp4");
    lifecycle.completeVariantSwitch(old);
    assertThat(next.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    lifecycle.completeVariantSwitch(visit);
    assertThat(next.getVariantHandles()).containsOnlyKeys("480p");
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
      "Should give a fresh job attempt one target segment duration for each segment it encodes before its first stored segment")
  void shouldGiveFreshJobAttemptOneTargetSegmentDurationForEachSegmentItEncodesBeforeItsFirstStored(
      String variantLabel, int segmentIndex, long expectedSeconds) {
    var session = variantLabel.equals("480p") ? startedLadderSession() : startedSession();
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);
    if (!variantLabel.equals(StreamSession.defaultVariant())) {
      segmentName = variantLabel + "/" + segmentName;
    }

    lifecycle.recover(
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
            .variantLabel(variantLabel)
            .segmentName(segmentName)
            .build());

    // The default 10 s stall threshold, plus 6 s for the first segment, plus 6 s for the preroll
    // segment that an encoded job attempt starting after segment 0 encodes before it.
    assertThat(lifecycle.timeUntilStall(session.getSessionId(), variantLabel))
        .isEqualTo(Duration.ofSeconds(expectedSeconds));
  }

  @Test
  @DisplayName(
      "Should bound a held request's wait by the time left before the tracked job attempt stalls")
  void shouldBoundHeldRequestsWaitByTimeLeftBeforeTrackedJobAttemptStalls() {
    var session = startedSession();
    segmentStore.addSegment(session.getSessionId(), "segment0.m4s", new byte[] {1});
    recover(session);

    clock.advance(Duration.ofSeconds(4));

    // Segment 0 took the attempt out of startup, so the 10 s stall threshold applies.
    assertThat(timeUntilStall(session)).isEqualTo(Duration.ofSeconds(6));
  }

  // ADR 0037: each progress report that advances the output restarts the stall clock, so a long
  // merged segment keeps its producer while FFmpeg's output advances.
  @Test
  @DisplayName("Should push back the stall deadline when the tracked job attempt reports progress")
  void shouldPushBackTheStallDeadlineWhenTheTrackedJobAttemptReportsProgress() {
    var session = startedSession();
    segmentStore.addSegment(session.getSessionId(), "segment0.m4s", new byte[] {1});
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
    segmentStore.addSegment(session.getSessionId(), "segment0.m4s", new byte[] {1});
    recover(session);
    clock.advance(Duration.ofSeconds(8));

    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(progressOf(session, UUID.randomUUID()));
    clock.advance(Duration.ofSeconds(8));

    assertThat(timeUntilStall(session)).isZero();
  }

  private static JobAttemptProgressedEvent progressOf(StreamSession session, UUID jobAttemptId) {
    return JobAttemptProgressedEvent.builder()
        .streamSessionId(session.getSessionId())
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
    transcodeExecutor.markDead(session.getSessionId());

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
    lifecycle.registerHls(sixtySecondSession);
    lifecycle.startFirstListedVariant(sixtySecondSession);
    transcodeExecutor.markDead(sixtySecondSession.getSessionId());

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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var first = transcodeExecutor.getStartedRequests().getFirst();

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(session.getSessionId())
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    transcodeExecutor.markDead(session.getSessionId());

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment7.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(7);
    assertThat(request.keyframeSeekPosition()).isEmpty();
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .hasValue(Duration.ofMillis(41_500));
  }

  @Test
  @DisplayName(
      "Should carry the last advertised segment's end in every job attempt, first and replacement")
  void shouldCarryTheLastAdvertisedSegmentsEndInEveryJobAttemptFirstAndReplacement() {
    var session =
        defaultSessionBuilder()
            .mediaProbe(defaultProbeBuilder().duration(Duration.ofMillis(60_018)).build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .build();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    transcodeExecutor.markDead(session.getSessionId());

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
    lifecycle.registerHls(sixtySecondSession);
    lifecycle.startFirstListedVariant(sixtySecondSession);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(sixtySecondSession.getSessionId())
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
    lifecycle.registerHls(sixtySecondSession);
    lifecycle.startFirstListedVariant(sixtySecondSession);
    transcodeExecutor.markDead(sixtySecondSession.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(sixtySecondSession.getSessionId())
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
        .containsExactly(session.getSessionId() + "/" + StreamSession.defaultVariant());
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

    assertThat(segmentStore.segmentExists(session.getSessionId(), "segment2.m4s")).isTrue();
    assertThat(session.getHandle()).contains(original);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should not resume for an older nearby request when a newer seek was suspended")
  void shouldNotResumeForAnOlderNearbyRequestWhenANewerSeekWasSuspended() {
    var session = startedSession();
    var id = session.getSessionId();
    var label = StreamSession.defaultVariant();
    var older = lifecycle.prepareRequestedVariant(id, label, "segment101.m4s");
    lifecycle.recover(lifecycle.prepareRequestedVariant(id, label, "segment100.m4s"));
    lifecycle.suspend(id);
    var suspended = session.getHandle().orElseThrow();

    assertThat(lifecycle.recover(older)).isEqualTo(RecoveryResult.SUPERSEDED);
    assertThat(session.getHandle()).contains(suspended);
    assertThat(suspended.status()).isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should leave a planned transition alone when status changes during target discovery")
  void shouldLeaveAPlannedTransitionAloneWhenStatusChangesDuringTargetDiscovery() {
    var session =
        recoverStalledAttemptAfter(
            current ->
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
  @DisplayName("Should retain the visit and its deadline when a request prevents eviction")
  void shouldRetainTheVisitAndItsDeadlineWhenARequestPreventsEviction() {
    var session = startedLadderSession();
    var id = session.getSessionId();
    var request = lifecycle.prepareRequestedVariant(id, "1080p", "1080p/segment2.m4s");
    lifecycle.recover(request);
    var cutoff = session.getLastAccessedAt().plusSeconds(1);
    clock.advance(Duration.ofSeconds(3));
    runtimeRegistry.beforeNextRemoval(() -> runtimeRegistry.touch(id, clock.instant()));

    assertThat(lifecycle.removeSessionIfLastAccessedBefore(id, cutoff)).isFalse();
    assertThat(lifecycle.isRequestedVariant(id, "480p")).isFalse();
    assertThat(lifecycle.timeUntilStall(id, "1080p")).isEqualTo(Duration.ofSeconds(19));
  }

  private UUID takeOverOnStop() {
    var newer = UUID.randomUUID();
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public void stopVariant(UUID sessionId, String label, UUID attemptId) {
            var session = runtimeRegistry.findById(sessionId).orElseThrow();
            markDead(sessionId, label);
            var replacement =
                TranscodeRequest.builder()
                    .sessionId(sessionId)
                    .variantLabel(label)
                    .attemptId(newer)
                    .sourcePath(session.getSourcePath())
                    .transcodeDecision(session.getTranscodeDecision())
                    .encoderPreset(EncoderPreset.FASTER)
                    .build();
            session.setVariantHandle(label, start(replacement));
            super.stopVariant(sessionId, label, attemptId);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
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
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should leave the new attempt running when a relocation stops the earlier attempt")
  void shouldLeaveTheNewAttemptRunningWhenARelocationStopsTheEarlierAttempt() {
    var newer = takeOverOnStop();
    var session = startedSession();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName("Should retain the new handle when switch cleanup stops the previous attempt")
  void shouldRetainTheNewHandleWhenSwitchCleanupStopsThePreviousAttempt() {
    var newer = takeOverOnStop();
    var session = switchingLadderSession(lifecycle);
    var switched =
        lifecycle.prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/segment2.m4s");

    lifecycle.completeVariantSwitch(switched);

    assertThat(session.getVariantHandle("480p").orElseThrow().attemptId()).isEqualTo(newer);
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), "480p")).isTrue();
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
          public boolean isRunning(UUID sessionId, String variantLabel) {
            return observations.remove();
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var session = startedSession();
    if (status == TranscodeStatus.SUSPENDED) {
      lifecycle.suspend(session.getSessionId());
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
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
  }

  @Test
  @DisplayName("Should advance to another target after a refused replacement dispatch")
  void shouldAdvanceToAnotherTargetAfterARefusedReplacementDispatch() {
    var session = startedSession();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getSessionId());
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
  }

  @Test
  @DisplayName("Should retry a refused worker when a replacement stores new output during dispatch")
  void shouldRetryARefusedWorkerWhenAReplacementStoresNewOutputDuringDispatch() {
    transcodeExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TranscodeHandle start(TranscodeRequest request, ExecutionTargetId target) {
            var handle = super.start(request, target);
            if (target.equals(LIBX264_WORKER)) {
              segmentStore.addSegment(request.sessionId(), "segment1.m4s", new byte[] {1});
            }

            return handle;
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var id = startedSession().getSessionId();
    var variant = StreamSession.defaultVariant();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.markDead(id);
    lifecycle.recover(lifecycle.prepareRequestedVariant(id, variant, "segment1.m4s"));
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);

    transcodeExecutor.acceptTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.markDead(id);
    lifecycle.recover(lifecycle.prepareRequestedVariant(id, variant, "segment2.m4s"));

    assertThat(transcodeExecutor.getStartedTargets())
        .containsExactly(LIBX264_WORKER, ExecutionTargetId.LOCAL);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 1, 2);
  }

  @Test
  @DisplayName("Should propagate a save failure after a worker accepts a replacement")
  void shouldPropagateASaveFailureAfterAWorkerAcceptsAReplacement() {
    var saveFailure = new TranscodeException("Cannot save the accepted replacement");
    runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public void save(StreamSession session) {
            if (!transcodeExecutor.getStartedTargets().isEmpty()) {
              throw saveFailure;
            }

            super.save(session);
          }
        };
    lifecycle = lifecycleWith(new MutexFactory<>(), 3);
    var session = startedSession();
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getSessionId());

    assertThatThrownBy(() -> recover(session)).isSameAs(saveFailure);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName("Should recover on an execution target when a suspended session cannot resume")
  void shouldRecoverOnExecutionTargetWhenSuspendedSessionCannotResume() {
    var session = startedSession();
    lifecycle.suspend(session.getSessionId());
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
    transcodeExecutor.failTerminally(session.getSessionId(), TranscodeFailure.OUTPUT_MISMATCH);

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(runtimeRegistry.findById(session.getSessionId()).orElseThrow().getHandle())
        .contains(session.getHandle().orElseThrow().withStatus(TranscodeStatus.FAILED));
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptId);
    assertThat(transcodeExecutor.getStartedRequests()).isEqualTo(startedRequests);
    assertThat(transcodeExecutor.terminalFailure(session.getSessionId()))
        .contains(TranscodeFailure.OUTPUT_MISMATCH);
  }

  @Test
  @DisplayName(
      "Should exhaust a suspended session when neither resume nor recovery can start a producer")
  void shouldExhaustSuspendedSessionWhenNeitherResumeNorRecoveryCanStartProducer() {
    var session = startedSession();
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.failUntargetedStarts();
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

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
    lifecycle.registerHls(session);

    lifecycle.startFirstListedVariant(session);

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.width()).isEqualTo(1080);
    assertThat(request.height()).isEqualTo(1920);
  }

  @Test
  @DisplayName("Should retain the variant geometry when recovering one ABR producer")
  void shouldRetainVariantGeometryWhenRecoveringOneAbrProducer() {
    var session = startedLadderSession();
    transcodeExecutor.markDead(session.getSessionId(), "480p");

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(session.getSessionId())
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
    var sessionId = session.getSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment1.m4s");
    var newer =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    lifecycle.recover(newer);

    var result = lifecycle.recover(older);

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
    var sessionId = session.getSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment101.m4s");
    lifecycle.recover(older);
    var newer =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    lifecycle.recover(newer);
    transcodeExecutor.markDead(sessionId);

    var olderResult = lifecycle.recover(older);
    var newerResult = lifecycle.recover(newer);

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
    var sessionId = session.getSessionId();
    var first =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment101.m4s");
    lifecycle.recover(first);
    var second =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment102.m4s");
    lifecycle.recover(second);
    var seek =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    lifecycle.recover(seek);
    segmentStore.addSegment(sessionId, "segment100.m4s", new byte[] {1});
    transcodeExecutor.markDead(sessionId);

    var secondResult = lifecycle.recover(second);
    var firstResult = lifecycle.recover(first);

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
    var sessionId = session.getSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    lifecycle.recover(older);
    transcodeExecutor.failUntargetedStarts();
    var newer =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment300.m4s");

    var result = lifecycle.recover(newer);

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
    var sessionId = session.getSessionId();
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment100.m4s");
    lifecycle.recover(older);
    lifecycle.suspend(sessionId);
    transcodeExecutor.failUntargetedStarts();
    var newer =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment300.m4s");

    var result = lifecycle.recover(newer);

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
    var sessionId = session.getSessionId();
    publishDefaultSegments(session, 0, 4);
    var older =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment5.m4s");
    var newer =
        lifecycle.prepareRequestedVariant(
            sessionId, StreamSession.defaultVariant(), "segment6.m4s");
    lifecycle.recover(older);
    lifecycle.recover(newer);
    clock.advance(Duration.ofSeconds(11));

    var newerResult = lifecycle.recover(newer);
    var olderResult = lifecycle.recover(older);

    assertThat(newerResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(olderResult).isEqualTo(RecoveryResult.WAITING);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 6, 5);
  }

  @Test
  @DisplayName(
      "Should report the variant not running when recovery finds a variant without a job attempt")
  void shouldReportTheVariantNotRunningWhenRecoveryFindsAVariantWithoutAJobAttempt() {
    var session = startedLadderSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(session.getSessionId())
                .variantLabel("720p")
                .segmentName("720p/segment2.m4s")
                .build());

    assertThat(result).isEqualTo(RecoveryResult.VARIANT_NOT_RUNNING);
    assertThat(startedSince(startedBefore)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should replace a dead variant at the current segment when its initialization segment is requested")
  void shouldReplaceADeadVariantAtTheCurrentSegmentWhenItsInitializationSegmentIsRequested() {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var request = lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/init.mp4");
    lifecycle.ensurePositioned(sessionId, "480p", "480p/segment50.m4s");
    transcodeExecutor.markDead(sessionId, "1080p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result = lifecycle.recover(request);

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            replacement -> {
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
    var sessionId = session.getSessionId();
    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment30.m4s");
    if (newestRequestedSegmentStored) {
      segmentStore.addSegment(sessionId, "480p/segment30.m4s", new byte[] {1});
    }

    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/init.mp4");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var sessionId = session.getSessionId();
    segmentStore.addSegment(sessionId, "480p/segment9.m4s", new byte[] {1});
    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment9.m4s");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/init.mp4");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(request -> assertThat(request.startSequenceNumber()).isEqualTo(9));
  }

  @Test
  @DisplayName("Should report session gone when recovery follows destruction")
  void shouldReportSessionGoneWhenRecoveryFollowsDestruction() {
    var session = startedSession();
    lifecycle.removeSession(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.SESSION_GONE);
  }

  @Test
  @DisplayName("Should leave the producer alone when the requested segment already exists")
  void shouldLeaveProducerAloneWhenRequestedSegmentAlreadyExists() {
    var session = startedSession();
    var attempt = session.getHandle().orElseThrow().attemptId();
    segmentStore.addSegment(session.getSessionId(), "segment2.m4s", new byte[] {1});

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
    transcodeExecutor.markDead(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(session.getHandle()).contains(handle);
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should recover a suspended variant when its siblings keep the session live")
  void shouldRecoverSuspendedVariantWhenItsSiblingsKeepSessionLive() {
    var session = startedLadderSession();
    var starting =
        lifecycle.prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/init.mp4");
    var sibling = session.getVariantHandle("480p").orElseThrow();
    var suspended =
        session.getVariantHandle("1080p").orElseThrow().withStatus(TranscodeStatus.SUSPENDED);
    session.setVariantHandle("1080p", suspended);
    transcodeExecutor.markDead(session.getSessionId(), "1080p");

    var result =
        lifecycle.recover(
            SegmentRequest.builder()
                .sessionId(session.getSessionId())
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
    transcodeExecutor.markDead(session.getSessionId());
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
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
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isFalse();
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
  }

  @Test
  @DisplayName("Should stop every producer under the session mutex when destroying")
  void shouldStopEveryProducerUnderTheSessionMutexWhenDestroying() {
    var session = startedSession();

    lifecycle.stopForDestroy(session.getSessionId());

    assertThat(transcodeExecutor.getStopped()).contains(session.getSessionId());
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isFalse();
  }

  private StreamSession startedTranscodeSession(String videoCodecFamily) {
    var session =
        abrSessionBuilder().transcodeDecision(fullTranscodeDecision(videoCodecFamily)).build();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  @Test
  @DisplayName("Should carry the faster preset when an H.264 variant job starts")
  void shouldCarryFasterPresetWhenH264VariantJobStarts() {
    startedTranscodeSession("h264");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.FASTER);
  }

  @Test
  @DisplayName("Should carry the fast preset when an AV1 variant job starts")
  void shouldCarryFastPresetWhenAv1VariantJobStarts() {
    startedTranscodeSession("av1");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.FAST);
  }

  @Test
  @DisplayName("Should carry the veryfast preset when an HEVC variant job starts")
  void shouldCarryVeryfastPresetWhenHevcVariantJobStarts() {
    startedTranscodeSession("hevc");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.VERYFAST);
  }

  @Test
  @DisplayName("Should carry the first attempt's preset when a replacement attempt starts")
  void shouldCarryTheFirstAttemptsPresetWhenReplacementAttemptStarts() {
    var session = startedTranscodeSession("hevc");
    var firstAttemptPreset = transcodeExecutor.getStartedRequests().getFirst().encoderPreset();
    transcodeExecutor.markDead(session.getSessionId(), "1080p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.recover(
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
            .variantLabel("1080p")
            .segmentName("1080p/segment2.m4s")
            .build());
    lifecycle.ensurePositioned(session.getSessionId(), "1080p", "1080p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .hasSize(2)
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(firstAttemptPreset);
  }

  @Test
  @DisplayName("Should carry the first attempt's preset when a suspended session resumes")
  void shouldCarryTheFirstAttemptsPresetWhenSuspendedSessionResumes() {
    var session = startedTranscodeSession("hevc");
    var firstAttemptPreset = transcodeExecutor.getStartedRequests().getFirst().encoderPreset();
    serverSettings.changeEncoderPreset(serverAdmin, "SLOWER");
    lifecycle.suspend(session.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(session.getSessionId(), "1080p", "1080p/segment5.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::encoderPreset)
        .isEqualTo(firstAttemptPreset);
  }

  @Test
  @DisplayName(
      "Should pin only the first-listed variant to the encoder backend of its first job attempt when a stream session starts")
  void
      shouldPinOnlyTheFirstListedVariantToTheEncoderBackendOfItsFirstJobAttemptWhenAStreamSessionStarts() {
    var session = sessionPinnedToLibx264(abrSessionBuilder());

    assertThat(session.getPinnedEncoder("1080p")).contains(libx264());
    assertThat(session.getPinnedEncoder("1080p").orElseThrow().keyframeVerified()).isTrue();
    assertThat(session.getPinnedEncoder("720p")).isEmpty();
  }

  @Test
  @DisplayName("Should pin no encoder backend when the variant copies the video")
  void shouldPinNoEncoderBackendWhenVariantCopiesTheVideo() {
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER));

    var session = startedSession();

    assertThat(session.getPinnedEncoder(StreamSession.defaultVariant())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should run a replacement attempt only on a worker with the pinned encoder backend when recovering a dead producer")
  void shouldRunReplacementAttemptOnlyOnWorkerWithPinnedEncoderBackendWhenRecoveringDeadProducer() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
    assertThat(session.getHandle().orElseThrow().encoder()).contains(libx264());
  }

  @Test
  @DisplayName(
      "Should run a replacement attempt only on a keyframe-verified worker when the pinned encoder is keyframe-verified")
  void
      shouldRunReplacementAttemptOnlyOnKeyframeVerifiedWorkerWhenPinnedEncoderIsKeyframeVerified() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setTargetEncoders(
        UNVERIFIED_LIBX264_WORKER, List.of(libx264NotKeyframeVerified()));
    transcodeExecutor.setExecutionTargets(List.of(UNVERIFIED_LIBX264_WORKER, LIBX264_WORKER));
    transcodeExecutor.markDead(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.WAITING);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(LIBX264_WORKER);
    assertThat(session.getHandle().orElseThrow().encoder()).contains(libx264());
    assertThat(session.getPinnedEncoder(StreamSession.defaultVariant())).contains(libx264());
  }

  @Test
  @DisplayName(
      "Should exhaust recovery when only a worker without keyframe verification has the pinned encoder backend")
  void shouldExhaustRecoveryWhenOnlyWorkerWithoutKeyframeVerificationHasPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setTargetEncoders(
        UNVERIFIED_LIBX264_WORKER, List.of(libx264NotKeyframeVerified()));
    transcodeExecutor.setExecutionTargets(List.of(UNVERIFIED_LIBX264_WORKER));
    transcodeExecutor.markDead(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should exhaust recovery without starting an attempt when no worker has the pinned encoder backend")
  void shouldExhaustRecoveryWithoutStartingAttemptWhenNoWorkerHasPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));
    transcodeExecutor.markDead(session.getSessionId());

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName(
      "Should keep an exhausted variant exhausted when only a worker without the pinned encoder backend joins")
  void shouldKeepExhaustedVariantExhaustedWhenOnlyWorkerWithoutPinnedEncoderBackendJoins() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of());
    transcodeExecutor.markDead(session.getSessionId());
    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should relocate a variant only onto its pinned encoder backend")
  void shouldRelocateVariantOnlyOntoItsPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::pinnedEncoder)
        .isEqualTo(Optional.of(libx264()));
    assertThat(session.getHandle().orElseThrow().encoder()).contains(libx264());
  }

  @Test
  @DisplayName("Should start no relocation when no worker has the pinned encoder backend")
  void shouldStartNoRelocationWhenNoWorkerHasPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));
    var sessionId = session.getSessionId();
    var variantLabel = StreamSession.defaultVariant();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    assertThatThrownBy(() -> lifecycle.ensurePositioned(sessionId, variantLabel, "segment100.m4s"))
        .isInstanceOf(TranscodeException.class);

    assertThat(startedSince(startedBefore)).isEmpty();
  }

  @Test
  @DisplayName("Should resume a suspended variant only on its pinned encoder backend")
  void shouldResumeSuspendedVariantOnlyOnItsPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(session.getHandle().orElseThrow().encoder()).contains(libx264());
  }

  @Test
  @DisplayName(
      "Should exhaust recovery of a suspended variant when no worker has its pinned encoder backend")
  void shouldExhaustRecoveryOfSuspendedVariantWhenNoWorkerHasItsPinnedEncoderBackend() {
    var session = sessionPinnedToLibx264(defaultSessionBuilder());
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER));

    assertThat(recover(session)).isEqualTo(RecoveryResult.EXHAUSTED);

    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  private StreamSession sessionPinnedToLibx264(StreamSession.StreamSessionBuilder session) {
    var started = session.transcodeDecision(fullTranscodeDecision("h264")).build();
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER));
    lifecycle.registerHls(started);
    lifecycle.startFirstListedVariant(started);
    return started;
  }

  @Test
  @DisplayName(
      "Should carry medium when a ServerAdmin sets medium before the next variant job starts")
  void shouldCarryMediumWhenServerAdminSetsMediumBeforeNextVariantJob() {
    serverSettings.changeEncoderPreset(serverAdmin, "MEDIUM");

    startedTranscodeSession("h264");

    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.MEDIUM);
  }

  @Test
  @DisplayName("Should keep the first preset when a worker refuses the first dispatch")
  void shouldKeepTheFirstPresetWhenAWorkerRefusesTheFirstDispatch() {
    var session = defaultLadderSessionBuilder().build();
    lifecycle.registerHls(session);
    transcodeExecutor.limitJobSlots(0);

    assertThatThrownBy(() -> lifecycle.startFirstListedVariant(session))
        .isInstanceOf(TranscodeException.class);
    serverSettings.changeEncoderPreset(serverAdmin, "SLOWER");
    transcodeExecutor.limitJobSlots(1);
    lifecycle.startFirstListedVariant(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::encoderPreset)
        .isEqualTo(EncoderPreset.FASTER);
  }

  @Test
  @DisplayName("Should keep the first preset when a replacement attempt starts after a change")
  void shouldKeepFirstPresetWhenReplacementAttemptStartsAfterChange() {
    var session = startedTranscodeSession("h264");
    serverSettings.changeEncoderPreset(serverAdmin, "SLOWER");
    transcodeExecutor.markDead(session.getSessionId(), "1080p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    lifecycle.recover(
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
            .variantLabel("1080p")
            .segmentName("1080p/segment2.m4s")
            .build());
    lifecycle.ensurePositioned(session.getSessionId(), "1080p", "1080p/segment100.m4s");

    assertThat(startedSince(startedBefore))
        .hasSize(2)
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.FASTER);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::attemptId)
        .doesNotHaveDuplicates();
  }

  @Test
  @DisplayName("Should carry the new preset when a variant starts after a change")
  void shouldCarryNewPresetWhenVariantStartsAfterChange() {
    startedTranscodeSession("h264");
    serverSettings.changeEncoderPreset(serverAdmin, "SLOWER");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    startedTranscodeSession("h264");

    assertThat(startedSince(startedBefore))
        .isNotEmpty()
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(EncoderPreset.SLOWER);
  }

  @Test
  @DisplayName(
      "Should pin a later variant at its own first job attempt and reuse each pin when a stopped variant starts again")
  void
      shouldPinALaterVariantAtItsOwnFirstJobAttemptAndReuseEachPinWhenAStoppedVariantStartsAgain() {
    transcodeExecutor.setTargetEncoders(LIBX264_WORKER, List.of(libx264()));
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    transcodeExecutor.setExecutionTargets(List.of(LIBX264_WORKER));
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getSessionId();
    var handles = session.getVariantHandles();
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    var firstAttempt = handles.get("480p").attemptId();
    serverSettings.changeEncoderPreset(serverAdmin, "SLOWER");
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, LIBX264_WORKER));

    lifecycle.prepareRequestedVariant(sessionId, "720p", "720p/segment3.m4s");
    assertThat(handles).containsOnlyKeys("720p");
    assertThat(session.getCurrentSegment()).isEqualTo(3);
    assertThat(session.getPinnedEncoder("480p")).contains(libx264());

    lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment9.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(
            TranscodeRequest::variantLabel,
            TranscodeRequest::startSequenceNumber,
            TranscodeRequest::encoderPreset,
            TranscodeRequest::pinnedEncoder)
        .containsExactly(
            tuple("480p", 0, EncoderPreset.FASTER, Optional.empty()),
            tuple("720p", 3, EncoderPreset.SLOWER, Optional.empty()),
            tuple("480p", 9, EncoderPreset.FASTER, Optional.of(libx264())));
    assertThat(session.getPinnedEncoder("720p")).contains(h264Nvenc());
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(handles.get("480p").attemptId()).isNotEqualTo(firstAttempt);
    assertThat(session.getCurrentSegment()).isEqualTo(9);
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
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
  @DisplayName("Should start a relocated copy attempt at its segment's first keyframe")
  void shouldStartARelocatedCopyAttemptAtItsSegmentsFirstKeyframe() {
    var session = startedIrregularCopySession();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment100.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(100);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(600_600));
  }

  @Test
  @DisplayName(
      "Should start a relocated copy attempt at its merged segment's keyframe with the session's"
          + " segment list")
  void shouldStartARelocatedCopyAttemptAtItsMergedSegmentsKeyframeWithTheSessionsSegmentList() {
    var session = startedMergedCopySession();

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment3.m4s");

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

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @Test
  @DisplayName("Should start a replacement copy attempt at its segment's first keyframe")
  void shouldStartAReplacementCopyAttemptAtItsSegmentsFirstKeyframe() {
    var session = startedIrregularCopySession();
    transcodeExecutor.markDead(session.getSessionId());

    recover(session);

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofMillis(15_015));
  }

  @Test
  @DisplayName("Should resume a suspended copy session at its requested segment's first keyframe")
  void shouldResumeASuspendedCopySessionAtItsRequestedSegmentsFirstKeyframe() {
    var session = startedIrregularCopySession();
    suspendHandle(session);

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment5.m4s");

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
        .hasValueSatisfying(
            starts -> {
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
    transcodeExecutor.markDead(session.getSessionId());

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

    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment2.m4s");

    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(2);
    assertThat(request.keyframeSeekPosition()).hasValue(Duration.ofSeconds(12));
    assertThat(request.mediaSegmentCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should refuse a request for the absorbed final grid interval as an unadvertised copy segment")
  void shouldRefuseARequestForTheAbsorbedFinalGridIntervalAsAnUnadvertisedCopySegment() {
    var session = startedCopySessionWhoseLastSegmentAbsorbsTheFinalGridInterval();
    transcodeExecutor.markDead(session.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var result =
        lifecycle.recover(
            earliestArrivingSegmentRequestBuilder()
                .sessionId(session.getSessionId())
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
  @DisplayName("Should bound a relocated encode's seek check by the chosen video's scanned end")
  void shouldBoundARelocatedEncodesSeekCheckByTheChosenVideosScannedEnd() {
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);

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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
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
    lifecycle.registerHls(session);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  private TranscodeRequest relocatedRequest(StreamSession session, int segmentIndex) {
    lifecycle.ensurePositioned(
        session.getSessionId(), StreamSession.defaultVariant(), "segment" + segmentIndex + ".m4s");
    var request = transcodeExecutor.getStartedRequests().getLast();
    assertThat(request.startSequenceNumber()).isEqualTo(segmentIndex);
    return request;
  }

  private TranscodeRequest replacementRequest(StreamSession session, int segmentIndex) {
    transcodeExecutor.markDead(session.getSessionId());
    lifecycle.recover(
        earliestArrivingSegmentRequestBuilder()
            .sessionId(session.getSessionId())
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
