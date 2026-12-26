package com.streamarr.server.services.watchprogress;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMovie;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildSeries;
import static com.streamarr.server.fixtures.SessionProgressFixture.progressBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.WatchStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.FakeWatchHistoryRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.WatchProgressProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Session Progress Service Tests")
class SessionProgressServiceTest {

  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private FakeSessionProgressRepository sessionProgressRepository;
  private FakeWatchHistoryRepository watchHistoryRepository;
  private FakeMediaFileRepository mediaFileRepository;
  private FakeMovieRepository movieRepository;
  private FakeEpisodeRepository episodeRepository;
  private FakeSeasonRepository seasonRepository;
  private FakeSeriesRepository seriesRepository;
  private CapturingEventPublisher eventPublisher;
  private WatchStatusService watchStatusService;
  private WatchProgressProperties properties;
  private SessionProgressService service;

  private static final UUID PROFILE_ID = UUID.randomUUID();
  private static final AuthenticatedIdentity IDENTITY =
      AuthenticatedIdentityFixture.profileScopedBuilder().profileId(PROFILE_ID).build();

  @BeforeEach
  void setUp() {
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    watchHistoryRepository = new FakeWatchHistoryRepository();
    sessionProgressRepository = new FakeSessionProgressRepository(watchHistoryRepository);
    mediaFileRepository = new FakeMediaFileRepository();
    movieRepository = new FakeMovieRepository();
    episodeRepository = new FakeEpisodeRepository();
    seasonRepository = new FakeSeasonRepository();
    seriesRepository = new FakeSeriesRepository();
    eventPublisher = new CapturingEventPublisher();
    watchStatusService =
        new WatchStatusService(
            sessionProgressRepository,
            watchHistoryRepository,
            mediaFileRepository,
            movieRepository,
            episodeRepository,
            seasonRepository,
            seriesRepository,
            eventPublisher,
            new FakeAuthorizationService(defaultIdentityBuilder().build()));
    properties =
        WatchProgressProperties.builder()
            .minPlayedPercent(5.0)
            .maxPlayedPercent(90.0)
            .maxRemainingSeconds(300)
            .build();
    service =
        new SessionProgressService(
            runtimeRegistry,
            lifecycleOver(runtimeRegistry),
            sessionProgressRepository,
            watchHistoryRepository,
            mediaFileRepository,
            properties,
            eventPublisher);
  }

  private static ProducerLifecycleService lifecycleOver(RuntimeStreamSessionRegistry registry) {
    return StreamingRigFixture.streamingRigBuilder()
        .transcodeExecutor(new FakeTranscodeExecutor())
        .segmentStore(new FakeSegmentStore())
        .properties(StreamingProperties.builder().build())
        .runtimeRegistry(registry)
        .build()
        .lifecycle();
  }

  private StreamSession addSession() {
    var session = StreamSessionFixture.buildActiveSessionOwnedBy(PROFILE_ID);
    runtimeRegistry.register(session);
    saveMediaFileForSession(session);
    return session;
  }

  private void saveMediaFileForSession(StreamSession session) {
    var mediaFile = buildMatchedMediaFile(movieRepository.save(buildMovie()).getId());
    mediaFile.setId(session.getMediaFileId());
    mediaFileRepository.save(mediaFile);
  }

  @Test
  @DisplayName("Should mark watched at the fixed media end when the source continues beyond it")
  void shouldMarkWatchedAtTheFixedMediaEndWhenTheSourceContinuesBeyondIt() {
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID))
            .fixedMediaEnd(Optional.of(Duration.ofSeconds(13)))
            .build();
    runtimeRegistry.register(session);
    saveMediaFileForSession(session);

    service.reportStreamSessionTimeline(
        IDENTITY, session.getStreamSessionId(), 13, PlaybackState.STOPPED);

    assertThat(watchHistoryRepository.findAll())
        .singleElement()
        .satisfies(history -> assertThat(history.getDurationSeconds()).isEqualTo(13));
    assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
  }

  private void markAsWatched(StreamSession session) {
    // Stop at 95% to trigger watched threshold
    service.reportStreamSessionTimeline(
        IDENTITY, session.getStreamSessionId(), (int) (7200 * 0.95), PlaybackState.STOPPED);
  }

  @Nested
  @DisplayName("Playback Session Of A Stream Session")
  class PlaybackSessionOfAStreamSession {

    @Test
    @DisplayName(
        "Should name the playback session of the stream session when the caller's Profile owns it")
    void shouldNameThePlaybackSessionOfTheStreamSessionWhenTheCallersProfileOwnsIt() {
      var session = addSession();

      var playbackSession = service.playbackSessionOf(IDENTITY, session.getStreamSessionId());

      assertThat(playbackSession).contains(session.getPlaybackSessionId());
    }

    @Test
    @DisplayName("Should name no playback session when another Profile owns the stream session")
    void shouldNameNoPlaybackSessionWhenAnotherProfileOwnsTheStreamSession() {
      var session = StreamSessionFixture.buildActiveSessionOwnedBy(UUID.randomUUID());
      runtimeRegistry.register(session);

      var playbackSession = service.playbackSessionOf(IDENTITY, session.getStreamSessionId());

      assertThat(playbackSession).isEmpty();
    }

    @Test
    @DisplayName(
        "Should name no playback session when this server instance does not hold the stream"
            + " session")
    void shouldNameNoPlaybackSessionWhenThisServerInstanceDoesNotHoldTheStreamSession() {
      var playbackSession = service.playbackSessionOf(IDENTITY, UUID.randomUUID());

      assertThat(playbackSession).isEmpty();
    }
  }

  @Nested
  @DisplayName("Timeline Reporting")
  class TimelineReporting {

    @Test
    @DisplayName(
        "Should leave the restarted stream session alone when it started again while an earlier"
            + " report was handled")
    void shouldLeaveTheRestartedStreamSessionAloneWhenItStartedAgainWhileAReportWasHandled() {
      var ended = addSession();
      var restarted =
          StreamSessionFixture.defaultSessionBuilder()
              .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
              .authority(ended.getAuthority())
              .build();
      restarted.setLastAccessedAt(Instant.EPOCH);
      runtimeRegistry.afterNextLookUp(() -> {
        runtimeRegistry.remove(ended.getRegistration());
        runtimeRegistry.register(restarted);
      });

      service.reportStreamSessionTimeline(
          IDENTITY, ended.getStreamSessionId(), 3600, PlaybackState.PAUSED);

      assertThat(restarted.getLatestTimelineReport()).isEmpty();
      assertThat(restarted.getLastAccessedAt()).isEqualTo(Instant.EPOCH);
      assertThat(eventPublisher.getEventsOfType(StreamSessionTimelineReportedEvent.class))
          .containsExactly(new StreamSessionTimelineReportedEvent(ended.getRegistration()));
      assertThat(sessionProgressRepository.findBySessionId(ended.getStreamSessionId()))
          .map(SessionProgress::getPositionSeconds)
          .contains(3600);
    }

    @Test
    @DisplayName("Should update session snapshot position when timeline reported")
    void shouldUpdateSessionSnapshotPositionWhenTimelineReported() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PLAYING);

      assertThat(session.getPlaybackSnapshot().positionSeconds()).isEqualTo(300);
    }

    @Test
    @DisplayName("Should update session snapshot state when timeline reported")
    void shouldUpdateSessionSnapshotStateWhenTimelineReported() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PAUSED);

      assertThat(session.getPlaybackSnapshot().state()).isEqualTo(PlaybackState.PAUSED);
    }

    @Test
    @DisplayName("Should persist watch progress when timeline reported")
    void shouldPersistWatchProgressWhenTimelineReported() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PLAYING);

      var progress = sessionProgressRepository.findBySessionId(session.getStreamSessionId());
      assertThat(progress).isPresent();
      assertThat(progress.get().getPositionSeconds()).isEqualTo(300);
      assertThat(progress.get().getProfileId()).isEqualTo(PROFILE_ID);
      assertThat(progress.get().getMediaFileId()).isEqualTo(session.getMediaFileId());
    }

    @Test
    @DisplayName("Should compute percent complete when duration available")
    void shouldComputePercentCompleteWhenDurationAvailable() {
      var session = addSession(); // 120 min duration

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getPercentComplete()).isCloseTo(50.0, within(0.1));
    }

    @Test
    @DisplayName("Should update existing progress when reported again")
    void shouldUpdateExistingProgressWhenReportedAgain() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PLAYING);
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 600, PlaybackState.PLAYING);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .isPresent();
      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getPositionSeconds()).isEqualTo(600);
    }

    @Test
    @DisplayName("Should clamp percent complete when position exceeds duration")
    void shouldClampPercentCompleteWhenPositionExceedsDuration() {
      var session = addSession(); // 120 min = 7200s

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 9999, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getPercentComplete()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("Should store duration seconds when timeline reported")
    void shouldStoreDurationSecondsWhenTimelineReported() {
      var session = addSession(); // 120 min = 7200s

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getDurationSeconds()).isEqualTo(7200);
    }

    @Test
    @DisplayName("Should return early when duration is zero")
    void shouldReturnEarlyWhenDurationIsZero() {
      var session =
          StreamSessionFixture.zeroDurationSessionBuilder()
              .authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID))
              .build();
      runtimeRegistry.register(session);

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 300, PlaybackState.PLAYING);

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @Test
    @DisplayName("Should throw when session not found")
    void shouldThrowWhenSessionNotFound() {
      var unknownId = UUID.randomUUID();

      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(IDENTITY, unknownId, 300, PlaybackState.PLAYING))
          .isInstanceOf(SessionNotFoundException.class);
    }

    @Test
    @DisplayName("Should throw when reporting timeline for session owned by another profile")
    void shouldThrowWhenReportingTimelineForSessionOwnedByAnotherProfile() {
      var session = addSession();
      var sessionId = session.getStreamSessionId();
      var otherProfile = AuthenticatedIdentityFixture.profileScopedBuilder().build();

      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(
                  otherProfile, sessionId, 300, PlaybackState.PLAYING))
          .isInstanceOf(SessionNotFoundException.class);

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @Test
    @DisplayName("Should not delete owner progress when stop reported by another profile")
    void shouldNotDeleteOwnerProgressWhenStopReportedByAnotherProfile() {
      var session = addSession();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);

      // A below-min-threshold STOPPED report would DISCARD the owner's resume point if
      // ownership were not enforced
      var sessionId = session.getStreamSessionId();
      var otherProfile = AuthenticatedIdentityFixture.profileScopedBuilder().build();
      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(
                  otherProfile, sessionId, 72, PlaybackState.STOPPED))
          .isInstanceOf(SessionNotFoundException.class);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .isPresent();
    }

    @Test
    @DisplayName("Should not mark watched when stopped above watched threshold by another profile")
    void shouldNotMarkWatchedWhenStoppedAboveWatchedThresholdByAnotherProfile() {
      var session = addSession();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);
      eventPublisher.clear();

      var sessionId = session.getStreamSessionId();
      var otherProfile = AuthenticatedIdentityFixture.profileScopedBuilder().build();
      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(
                  otherProfile, sessionId, 6840, PlaybackState.STOPPED))
          .isInstanceOf(SessionNotFoundException.class);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .isPresent();
      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should treat session owned by another profile as not found when reading progress")
    void shouldTreatSessionOwnedByAnotherProfileAsNotFoundWhenReadingProgress() {
      var session = StreamSessionFixture.buildActiveSessionOwnedBy(UUID.randomUUID());
      runtimeRegistry.register(session);
      saveMediaFileForSession(session);

      var sessionId = session.getStreamSessionId();
      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(IDENTITY, sessionId, 6840, PlaybackState.STOPPED))
          .isInstanceOf(SessionNotFoundException.class);

      assertThat(sessionProgressRepository.count()).isZero();
      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should not persist progress when position seconds is negative")
    void shouldNotPersistProgressWhenPositionSecondsIsNegative() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), -100, PlaybackState.PLAYING);

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @Test
    @DisplayName("Should not delete existing progress when stopped with negative position")
    void shouldNotDeleteExistingProgressWhenStoppedWithNegativePosition() {
      var session = addSession();
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, session.getMediaFileId())
              .sessionId(session.getStreamSessionId())
              .positionSeconds(3600)
              .build());

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), -100, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .isPresent();
    }
  }

  // The service under test is a server instance that shares the database with the one that held
  // the stream session, after the stream session moved or ended (ADR 0119).
  @Nested
  @DisplayName("Stream Sessions That This Server Instance Does Not Hold")
  class StreamSessionsThatThisServerInstanceDoesNotHold {

    private FakeRuntimeStreamSessionRegistry otherInstanceRegistry;
    private SessionProgressService otherInstance;

    @BeforeEach
    void setUpTheServerInstanceThatHeldTheStreamSession() {
      otherInstanceRegistry = new FakeRuntimeStreamSessionRegistry();
      otherInstance =
          new SessionProgressService(
              otherInstanceRegistry,
              lifecycleOver(otherInstanceRegistry),
              sessionProgressRepository,
              watchHistoryRepository,
              mediaFileRepository,
              properties,
              new CapturingEventPublisher());
    }

    @Test
    @DisplayName(
        "Should mark the item watched when a stream session paused on another server instance"
            + " stops at 95 percent")
    void shouldMarkTheItemWatchedWhenAStreamSessionPausedOnAnotherServerInstanceStopsAt95Percent() {
      var session = pausedOnTheOtherInstance(IDENTITY, 6840);

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 6840, PlaybackState.STOPPED);

      var itemId =
          mediaFileRepository.findById(session.getMediaFileId()).orElseThrow().getMediaId();
      assertThat(watchHistoryRepository.findAll())
          .singleElement()
          .satisfies(completion -> {
            assertThat(completion.getStreamSessionId()).isEqualTo(session.getStreamSessionId());
            assertThat(completion.getProfileId()).isEqualTo(PROFILE_ID);
            assertThat(completion.getCollectableId()).isEqualTo(itemId);
            assertThat(completion.getDurationSeconds()).isEqualTo(7200);
          });
      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
    }

    @Test
    @DisplayName(
        "Should discard the stored progress when a stream session paused on another server"
            + " instance stops below 5 percent")
    void
        shouldDiscardTheStoredProgressWhenAStreamSessionPausedOnAnotherServerInstanceStopsBelow5Percent() {
      var session = pausedOnTheOtherInstance(IDENTITY, 3600);

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 144, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
      assertThat(watchHistoryRepository.findAll()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
        value = PlaybackState.class,
        names = {"PLAYING", "PAUSED"})
    @DisplayName(
        "Should store the reported position without completing the item when a stream session"
            + " paused on another server instance reports it")
    void shouldStoreTheReportedPositionWithoutCompletingTheItemWhenAStreamSessionPausedElsewhere(
        PlaybackState state) {
      var session = pausedOnTheOtherInstance(IDENTITY, 3600);

      service.reportStreamSessionTimeline(IDENTITY, session.getStreamSessionId(), 6840, state);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .get()
          .extracting(SessionProgress::getPositionSeconds, SessionProgress::getPercentComplete)
          .containsExactly(6840, 95.0);
      assertThat(watchHistoryRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should announce no timeline report when this server instance does not hold the stream"
            + " session")
    void shouldAnnounceNoTimelineReportWhenThisServerInstanceDoesNotHoldTheStreamSession() {
      var session = pausedOnTheOtherInstance(IDENTITY, 3600);

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3700, PlaybackState.PAUSED);

      assertThat(eventPublisher.getEventsOfType(StreamSessionTimelineReportedEvent.class))
          .isEmpty();
    }

    @Test
    @DisplayName(
        "Should answer session not found and keep the progress when another Profile paused the"
            + " stream session on another server instance")
    void shouldAnswerSessionNotFoundAndKeepTheProgressWhenAnotherProfilePausedTheStreamSession() {
      var owner = AuthenticatedIdentityFixture.profileScopedBuilder().build();
      var sessionId = pausedOnTheOtherInstance(owner, 3600).getStreamSessionId();

      assertThatThrownBy(() ->
              service.reportStreamSessionTimeline(IDENTITY, sessionId, 144, PlaybackState.STOPPED))
          .isInstanceOf(SessionNotFoundException.class);

      assertThat(sessionProgressRepository.findBySessionId(sessionId))
          .get()
          .extracting(SessionProgress::getPositionSeconds)
          .isEqualTo(3600);
    }

    private StreamSession pausedOnTheOtherInstance(AuthenticatedIdentity viewer, int position) {
      var session = StreamSessionFixture.buildActiveSessionOwnedBy(viewer.profileId());
      otherInstanceRegistry.register(session);
      saveMediaFileForSession(session);
      otherInstance.reportStreamSessionTimeline(
          viewer, session.getStreamSessionId(), position, PlaybackState.PAUSED);
      return session;
    }
  }

  @Nested
  @DisplayName("Stopped Threshold Logic")
  class StoppedThresholdLogic {

    @Test
    @DisplayName("Should delete progress when stopped below min threshold")
    void shouldDeleteProgressWhenStoppedBelowMinThreshold() {
      var session = addSession(); // 7200s duration
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);
      assertThat(sessionProgressRepository.count()).isEqualTo(1);

      // Stop at 2% (144s / 7200s) — below 5% threshold
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 144, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stopThresholdCases")
    @DisplayName("Should apply stop thresholds when playback stopped")
    void shouldApplyStopThresholdsWhenPlaybackStopped(
        String description, int positionSeconds, boolean expectPersisted) {
      var session = addSession(); // 7200s duration

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), positionSeconds, PlaybackState.STOPPED);

      var progress = sessionProgressRepository.findBySessionId(session.getStreamSessionId());
      if (expectPersisted) {
        assertThat(progress).isPresent();
        assertThat(progress.get().getPositionSeconds()).isEqualTo(positionSeconds);
      } else {
        assertThat(progress).isEmpty();
      }
    }

    static Stream<Arguments> stopThresholdCases() {
      return Stream.of(
          Arguments.of("above max percent marks watched (93%)", 6696, false),
          Arguments.of("exact max percent marks watched (90%, prod uses '>=')", 6480, false),
          Arguments.of("exact min percent persists (5%, prod uses '<')", 360, true),
          Arguments.of("between thresholds persists (50%)", 3600, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("markWatchedThresholdCases")
    @DisplayName("Should delete session progress when stopped and watched threshold is met")
    void shouldDeleteSessionProgressWhenWatchedThresholdMet(
        String description, int durationSeconds, int positionSeconds) {
      var session =
          StreamSessionFixture.sessionWithDurationBuilder(durationSeconds)
              .authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID))
              .build();
      runtimeRegistry.register(session);
      saveMediaFileForSession(session);
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), durationSeconds / 2, PlaybackState.PAUSED);
      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .isPresent();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), positionSeconds, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
      var collectableId =
          mediaFileRepository.findById(session.getMediaFileId()).orElseThrow().getMediaId();
      assertThat(watchHistoryRepository.findAll())
          .singleElement()
          .satisfies(completion -> {
            assertThat(completion.getProfileId()).isEqualTo(PROFILE_ID);
            assertThat(completion.getCollectableId()).isEqualTo(collectableId);
          });
    }

    static Stream<Arguments> markWatchedThresholdCases() {
      return Stream.of(
          Arguments.of("remaining time below max remaining seconds", 2400, 2150),
          Arguments.of("exact max remaining seconds boundary", 2400, 2100),
          Arguments.of("short content above max resume percent", 120, 110));
    }

    @ParameterizedTest
    @EnumSource(
        value = PlaybackState.class,
        names = {"PLAYING", "PAUSED"})
    @DisplayName("Should not apply thresholds when not stopped")
    void shouldNotApplyThresholdsWhenNotStopped(PlaybackState state) {
      var session = addSession(); // 7200s duration

      // Report at 95% — thresholds only apply on STOPPED
      service.reportStreamSessionTimeline(IDENTITY, session.getStreamSessionId(), 6840, state);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getPositionSeconds()).isEqualTo(6840);
    }

    @Test
    @DisplayName(
        "Should not mark short content as watched via remaining seconds threshold when duration is below max remaining")
    void
        shouldNotMarkShortContentAsWatchedViaRemainingSecondsThresholdWhenDurationIsBelowMaxRemaining() {
      var shortSession =
          StreamSessionFixture.sessionWithDurationBuilder(120) // 2 min trailer
              .authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID))
              .build();
      runtimeRegistry.register(shortSession);
      saveMediaFileForSession(shortSession);

      // Stop at 8.3% (10s / 120s) — above 5% min, 110s remaining < 300s maxRemaining
      // Without the duration guard this would incorrectly trigger MARK_WATCHED
      service.reportStreamSessionTimeline(
          IDENTITY, shortSession.getStreamSessionId(), 10, PlaybackState.STOPPED);

      var progress =
          sessionProgressRepository
              .findBySessionId(shortSession.getStreamSessionId())
              .orElseThrow();
      assertThat(progress.getPositionSeconds()).isEqualTo(10);
    }
  }

  @Nested
  @DisplayName("Media End")
  class MediaEnd {

    // The header of a file cut near 14 s states 30 s. Measured against the header, a viewer who
    // plays the file to its end stops at 47 %, so the file never completes and every resume
    // starts in its last segment.
    @Test
    @DisplayName(
        "Should mark a file watched when playback stops at the scanned media end and the container"
            + " header overstates the file's length")
    void shouldMarkAFileWatchedWhenPlaybackStopsAtTheScannedMediaEndOfAnOverstatedFile() {
      var session = addSessionScannedToEndAt(Duration.ofSeconds(30), Duration.ofMillis(14_250));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 14, PlaybackState.STOPPED);

      assertThat(watchHistoryRepository.count()).isOne();
      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
    }

    @Test
    @DisplayName(
        "Should measure progress against the scanned media end when the container header"
            + " overstates the file's length")
    void shouldMeasureProgressAgainstTheScannedMediaEndWhenTheHeaderOverstatesTheLength() {
      var session = addSessionScannedToEndAt(Duration.ofSeconds(30), Duration.ofMillis(14_250));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 7, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getDurationSeconds()).isEqualTo(14);
      assertThat(progress.getPercentComplete()).isEqualTo(50.0);
    }

    // A file that was written to a pipe states no duration, so its header reads as zero.
    @Test
    @DisplayName(
        "Should store progress against the scanned media end when the container header states no"
            + " duration")
    void shouldStoreProgressAgainstTheScannedMediaEndWhenTheHeaderStatesNoDuration() {
      var session = addSessionScannedToEndAt(Duration.ZERO, Duration.ofMillis(14_250));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 7, PlaybackState.PLAYING);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .get()
          .extracting(SessionProgress::getDurationSeconds)
          .isEqualTo(14);
    }

    // The scan read the last sample 42 ms before the duration that the header states. That is
    // inside the allowance of 1 s, so a healthy file is measured as before.
    @Test
    @DisplayName(
        "Should measure progress against the container's duration when the scan agrees with the"
            + " container header")
    void shouldMeasureProgressAgainstTheContainersDurationWhenTheScanAgreesWithTheHeader() {
      var session = addSessionScannedToEndAt(Duration.ofSeconds(30), Duration.ofMillis(29_958));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 15, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getDurationSeconds()).isEqualTo(30);
      assertThat(progress.getPercentComplete()).isEqualTo(50.0);
    }

    // A job attempt's FFmpeg can stop at a read error and still report an end, so only a keyframe
    // packet scan moves the media end. Until a scan reads this file, it is measured as before.
    @Test
    @DisplayName(
        "Should measure progress against the container's duration when only a job attempt"
            + " reported the file's end")
    void shouldMeasureProgressAgainstTheContainersDurationWhenOnlyAJobAttemptReportedTheEnd() {
      var session =
          addSessionWithLearnedEnds(
              learnedEnd().fromPacketScan(false),
              Duration.ofSeconds(30),
              Duration.ofMillis(14_250));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 15, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getDurationSeconds()).isEqualTo(30);
      assertThat(progress.getPercentComplete()).isEqualTo(50.0);
    }

    // A player that can select an audio track inside a directly played file switches tracks in
    // place, and the server sees only byte-range requests (ADR 0045). A stop at 55 s is 92 % of the
    // session's audio track, and 46 % of the file's other audio track.
    @Test
    @DisplayName(
        "Should keep a resume position when direct play stops before the end of a longer audio"
            + " track that the file holds")
    void shouldKeepAResumePositionWhenDirectPlayStopsBeforeTheEndOfALongerAudioTrack() {
      var session =
          addSessionOfAFileWhoseSecondAudioTrackEndsLater(
              StreamSessionFixture.directPlaySessionBuilder()
                  .directPlayAudioTrackPosition(OptionalInt.of(0)));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 55, PlaybackState.STOPPED);

      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .get()
          .extracting(SessionProgress::getPositionSeconds)
          .isEqualTo(55);
    }

    @Test
    @DisplayName(
        "Should measure direct-play progress against the longest audio track when a second track"
            + " ends later")
    void shouldMeasureDirectPlayProgressAgainstTheLongestAudioTrackWhenASecondTrackEndsLater() {
      var session =
          addSessionOfAFileWhoseSecondAudioTrackEndsLater(
              StreamSessionFixture.directPlaySessionBuilder()
                  .directPlayAudioTrackPosition(OptionalInt.of(0)));

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 60, PlaybackState.PLAYING);

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getDurationSeconds()).isEqualTo(120);
      assertThat(progress.getPercentComplete()).isEqualTo(50.0);
    }

    // An HLS stream session delivers its own audio track only, so the file's other audio track
    // cannot play in it.
    @Test
    @DisplayName(
        "Should mark a file watched when an HLS session stops near the end of its own audio track"
            + " and another audio track ends later")
    void shouldMarkAFileWatchedWhenAnHlsSessionStopsNearTheEndOfItsOwnAudioTrack() {
      var session =
          addSessionOfAFileWhoseSecondAudioTrackEndsLater(
              StreamSessionFixture.defaultSessionBuilder());

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 55, PlaybackState.STOPPED);

      assertThat(watchHistoryRepository.count()).isOne();
      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
    }

    private StreamSession addSessionScannedToEndAt(
        Duration containerDuration, Duration scannedAudioEnd) {
      return addSessionWithLearnedEnds(
          learnedEnd().fromPacketScan(true), containerDuration, scannedAudioEnd);
    }

    private static LearnedStreamEnd.LearnedStreamEndBuilder learnedEnd() {
      return LearnedStreamEnd.builder().snapshot(new SourceFileSnapshot(1, Instant.EPOCH));
    }

    // A session of a file whose header states the container duration, and whose video ends one
    // frame before its audio, as the source of the learned ends read them.
    private StreamSession addSessionWithLearnedEnds(
        LearnedStreamEnd.LearnedStreamEndBuilder learned,
        Duration containerDuration,
        Duration audioEnd) {
      var mediaFileId = UUID.randomUUID();
      learned.mediaFileId(mediaFileId);
      var probe =
          StreamSessionFixture.defaultProbeBuilder()
              .duration(containerDuration)
              .streams(
                  List.of(
                      StreamInfo.builder().index(0).codecType("video").build(),
                      StreamInfo.builder().index(1).codecType("audio").build()))
              .build()
              .withLearnedEndTimes(
                  List.of(
                      learned.streamIndex(0).endTime(audioEnd.minusMillis(42)).build(),
                      learned.streamIndex(1).endTime(audioEnd).build()));
      return addSession(
          StreamSessionFixture.defaultSessionBuilder().mediaFileId(mediaFileId).mediaProbe(probe));
    }

    // A session of a file whose header states 120 s. A keyframe packet scan read the video and the
    // session's audio track to 60 s, and the file's second audio track to 120 s.
    private StreamSession addSessionOfAFileWhoseSecondAudioTrackEndsLater(
        StreamSession.StreamSessionBuilder delivery) {
      var mediaFileId = UUID.randomUUID();
      var scanned = learnedEnd().fromPacketScan(true).mediaFileId(mediaFileId);
      var probe =
          StreamSessionFixture.defaultProbeBuilder()
              .duration(Duration.ofSeconds(120))
              .streams(
                  List.of(
                      StreamInfo.builder().index(0).codecType("video").build(),
                      StreamInfo.builder().index(1).codecType("audio").build(),
                      StreamInfo.builder().index(2).codecType("audio").build()))
              .build()
              .withLearnedEndTimes(
                  List.of(
                      scanned.streamIndex(0).endTime(Duration.ofSeconds(60)).build(),
                      scanned.streamIndex(1).endTime(Duration.ofSeconds(60)).build(),
                      scanned.streamIndex(2).endTime(Duration.ofSeconds(120)).build()));
      return addSession(delivery.mediaFileId(mediaFileId).mediaProbe(probe));
    }

    private StreamSession addSession(StreamSession.StreamSessionBuilder builder) {
      var session =
          builder.authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID)).build();
      runtimeRegistry.register(session);
      saveMediaFileForSession(session);
      return session;
    }
  }

  @Nested
  @DisplayName("Watch State Changed Events")
  class WatchStateChangedEvents {

    @Test
    @DisplayName("Should publish one change naming the movie when a stop marks the movie watched")
    void shouldPublishOneChangeNamingTheMovieWhenAStopMarksTheMovieWatched() {
      var session = addSession();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);
      eventPublisher.clear();

      markAsWatched(session);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(itemIdOf(session)));
    }

    @Test
    @DisplayName("Should publish a change naming the item when a playing report moves the position")
    void shouldPublishAChangeNamingTheItemWhenAPlayingReportMovesThePosition() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(itemIdOf(session)));
    }

    @Test
    @DisplayName("Should publish a change naming the item when a stop keeps the progress")
    void shouldPublishAChangeNamingTheItemWhenAStopKeepsTheProgress() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.STOPPED);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(itemIdOf(session)));
    }

    @Test
    @DisplayName("Should publish nothing when a paused report repeats the stored position")
    void shouldPublishNothingWhenAPausedReportRepeatsTheStoredPosition() {
      var session = addSession();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PAUSED);
      eventPublisher.clear();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PAUSED);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should publish a change when a discard deletes the session's progress")
    void shouldPublishAChangeWhenADiscardDeletesTheSessionsProgress() {
      var session = addSession();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);
      eventPublisher.clear();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 72, PlaybackState.STOPPED);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(itemIdOf(session)));
    }

    @Test
    @DisplayName("Should publish nothing when a discard finds no progress for the session")
    void shouldPublishNothingWhenADiscardFindsNoProgressForTheSession() {
      var session = addSession();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 72, PlaybackState.STOPPED);

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    private UUID itemIdOf(StreamSession session) {
      return mediaFileRepository.findById(session.getMediaFileId()).orElseThrow().getMediaId();
    }
  }

  @Nested
  @DisplayName("Media Files Without An Item")
  class MediaFilesWithoutAnItem {

    private StreamSession addSessionForFileWithoutItem() {
      var session = StreamSessionFixture.buildActiveSessionOwnedBy(PROFILE_ID);
      runtimeRegistry.register(session);
      var mediaFile =
          MediaFile.builder()
              .filename("file-" + UUID.randomUUID() + ".mkv")
              .filepathUri("/media/" + UUID.randomUUID() + ".mkv")
              .status(MediaFileStatus.METADATA_NOT_FOUND)
              .build();
      mediaFile.setId(session.getMediaFileId());
      mediaFileRepository.save(mediaFile);
      return session;
    }

    static Stream<Arguments> reportsThatKeepThePosition() {
      return Stream.of(
          Arguments.of(3600, PlaybackState.PLAYING),
          Arguments.of(3600, PlaybackState.PAUSED),
          Arguments.of(3600, PlaybackState.STOPPED),
          Arguments.of((int) (7200 * 0.95), PlaybackState.STOPPED));
    }

    @ParameterizedTest(name = "{1} at {0} seconds")
    @MethodSource("reportsThatKeepThePosition")
    @DisplayName("Should save the position and publish nothing when the file has no item")
    void shouldSaveThePositionAndPublishNothingWhenTheFileHasNoItem(
        int positionSeconds, PlaybackState state) {
      var session = addSessionForFileWithoutItem();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), positionSeconds, state);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId()))
          .get()
          .extracting(SessionProgress::getPositionSeconds)
          .isEqualTo(positionSeconds);
      assertThat(watchHistoryRepository.findAll()).isEmpty();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should delete the progress and publish nothing when a discard reaches no item")
    void shouldDeleteTheProgressAndPublishNothingWhenADiscardReachesNoItem() {
      var session = addSessionForFileWithoutItem();
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 72, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }
  }

  @Nested
  @DisplayName("Progress Retention")
  class ProgressRetention {

    @Test
    @DisplayName("Should retain last progress when stream session ends without stopped")
    void shouldRetainLastProgressWhenStreamSessionEndsWithoutStopped() {
      var session = addSession();

      // Report PLAYING at 50%
      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 3600, PlaybackState.PLAYING);

      // The stream session ends without a STOPPED report (client crash)
      runtimeRegistry.remove(session.getRegistration());

      var progress =
          sessionProgressRepository.findBySessionId(session.getStreamSessionId()).orElseThrow();
      assertThat(progress.getPositionSeconds()).isEqualTo(3600);
    }
  }

  @Nested
  @DisplayName("Watch Progress Reset")
  class WatchProgressReset {

    @Test
    @DisplayName("Should delete all progress when resetting movie")
    void shouldDeleteAllProgressWhenResettingMovie() {
      var movieId = movieRepository.save(buildMovie()).getId();
      mediaFileRepository.save(buildMatchedMediaFile(movieId));
      var mediaFile = mediaFileRepository.findByMediaId(movieId).getFirst();

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mediaFile.getId()).positionSeconds(3600).build());
      assertThat(sessionProgressRepository.count()).isEqualTo(1);

      watchStatusService.markUnwatched(IDENTITY, movieId);

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @Test
    @DisplayName("Should delete all episode progress when resetting season")
    void shouldDeleteAllEpisodeProgressWhenResettingSeason() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var ep1 = episodeRepository.save(Episode.builder().episodeNumber(1).season(season).build());
      var ep2 = episodeRepository.save(Episode.builder().episodeNumber(2).season(season).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      var mf2 = mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));
      ep1.addFile(mf1);
      ep2.addFile(mf2);

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf2.getId()).positionSeconds(600).build());
      assertThat(sessionProgressRepository.count()).isEqualTo(2);

      watchStatusService.markUnwatched(IDENTITY, season.getId());

      assertThat(sessionProgressRepository.count()).isZero();
    }

    @Test
    @DisplayName("Should delete all episode progress when resetting series")
    void shouldDeleteAllEpisodeProgressWhenResettingSeries() {
      var series = seriesRepository.save(buildSeries());
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      var ep1 = episodeRepository.save(Episode.builder().episodeNumber(1).season(s1).build());
      var ep2 = episodeRepository.save(Episode.builder().episodeNumber(1).season(s2).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      var mf2 = mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));
      ep1.addFile(mf1);
      ep2.addFile(mf2);

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf2.getId()).positionSeconds(600).build());
      assertThat(sessionProgressRepository.count()).isEqualTo(2);

      watchStatusService.markUnwatched(IDENTITY, series.getId());

      assertThat(sessionProgressRepository.count()).isZero();
    }
  }

  @Nested
  @DisplayName("Session Progress Persistence")
  class SessionProgressPersistence {

    private SessionPair reportTwoSessionsOnSameMediaFile() {
      var first = addSession();
      var second = addSessionForMediaFile(first.getMediaFileId());

      service.reportStreamSessionTimeline(
          IDENTITY, first.getStreamSessionId(), 300, PlaybackState.PLAYING);
      service.reportStreamSessionTimeline(
          IDENTITY, second.getStreamSessionId(), 600, PlaybackState.PLAYING);
      return new SessionPair(first, second);
    }

    private record SessionPair(StreamSession first, StreamSession second) {}

    @Test
    @DisplayName("Should persist separate rows for two sessions on same media file")
    void shouldPersistSeparateRowsForTwoSessionsOnSameMediaFile() {
      var sessions = reportTwoSessionsOnSameMediaFile();

      assertThat(sessionProgressRepository.count()).isEqualTo(2);

      var sp1 =
          sessionProgressRepository
              .findBySessionId(sessions.first().getStreamSessionId())
              .orElseThrow();
      var sp2 =
          sessionProgressRepository
              .findBySessionId(sessions.second().getStreamSessionId())
              .orElseThrow();
      assertThat(sp1.getPositionSeconds()).isEqualTo(300);
      assertThat(sp2.getPositionSeconds()).isEqualTo(600);
    }

    @Test
    @DisplayName(
        "Should delete only the discarded session's progress when one of two sessions is discarded")
    void shouldDeleteOnlyTheDiscardedSessionsProgressWhenOneOfTwoSessionsIsDiscarded() {
      var sessions = reportTwoSessionsOnSameMediaFile();

      // Stop first session below min threshold (< 5% of 7200s = 360s) → DISCARD
      service.reportStreamSessionTimeline(
          IDENTITY, sessions.first().getStreamSessionId(), 100, PlaybackState.STOPPED);

      assertThat(sessionProgressRepository.count()).isEqualTo(1);
      assertThat(sessionProgressRepository.findBySessionId(sessions.second().getStreamSessionId()))
          .isPresent();
      assertThat(sessionProgressRepository.findBySessionId(sessions.first().getStreamSessionId()))
          .isEmpty();
    }
  }

  @Nested
  @DisplayName("Re-watch Flows")
  class ReWatchFlows {

    @Test
    @DisplayName("Should accumulate watch history on re-watch completion")
    void shouldAccumulateWatchHistoryOnReWatchCompletion() {
      var session1 = addSession();
      markAsWatched(session1);

      assertThat(watchHistoryRepository.count()).isEqualTo(1);

      var session2 = addSessionForMediaFile(session1.getMediaFileId());
      markAsWatched(session2);

      assertThat(watchHistoryRepository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Should save one completion and publish one change when a stopped report repeats")
    void shouldSaveOneCompletionAndPublishOneChangeWhenAStoppedReportRepeats() {
      var session = addSession();

      markAsWatched(session);
      markAsWatched(session);

      assertThat(watchHistoryRepository.count()).isEqualTo(1);
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).hasSize(1);
    }

    @Test
    @DisplayName(
        "Should save no progress and publish nothing when a report follows the completing stop")
    void shouldSaveNoProgressAndPublishNothingWhenAReportFollowsTheCompletingStop() {
      var session = addSession();
      markAsWatched(session);
      eventPublisher.clear();

      service.reportStreamSessionTimeline(
          IDENTITY, session.getStreamSessionId(), 6000, PlaybackState.PLAYING);

      assertThat(sessionProgressRepository.findBySessionId(session.getStreamSessionId())).isEmpty();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should dismiss history without deleting rows when a movie is marked unwatched")
    void shouldDismissHistoryWithoutDeletingRowsWhenAMovieIsMarkedUnwatched() {
      var session = addSession();
      markAsWatched(session);

      var collectableId =
          mediaFileRepository.findById(session.getMediaFileId()).orElseThrow().getMediaId();
      watchStatusService.markUnwatched(IDENTITY, collectableId);

      assertThat(watchHistoryRepository.count()).isEqualTo(1);
      var history = watchHistoryRepository.findAll().getFirst();
      assertThat(history.getDismissedAt()).isNotNull();
    }

    @Test
    @DisplayName("Should show watched when a rewatch completes after the movie is marked unwatched")
    void shouldShowWatchedWhenARewatchCompletesAfterTheMovieIsMarkedUnwatched() {
      var session1 = addSession();
      markAsWatched(session1);
      var collectableId =
          mediaFileRepository.findById(session1.getMediaFileId()).orElseThrow().getMediaId();
      watchStatusService.markUnwatched(IDENTITY, collectableId);
      assertThat(
              watchStatusService.getWatchStatusForMoviesAndEpisodes(
                  PROFILE_ID, List.of(collectableId)))
          .containsEntry(collectableId, WatchStatus.UNWATCHED);

      var session2 = addSessionForMediaFile(session1.getMediaFileId());
      markAsWatched(session2);

      assertThat(
              watchStatusService.getWatchStatusForMoviesAndEpisodes(
                  PROFILE_ID, List.of(collectableId)))
          .containsEntry(collectableId, WatchStatus.WATCHED);
    }
  }

  private StreamSession addSessionForMediaFile(UUID mediaFileId) {
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .mediaFileId(mediaFileId)
            .authority(StreamSessionFixture.playbackAuthorityFor(PROFILE_ID))
            .build();
    runtimeRegistry.register(session);
    return session;
  }

  private static WatchStateChangedEvent watchStateChange(UUID itemId) {
    return WatchStateChangedEvent.builder()
        .accountId(IDENTITY.accountId())
        .profileId(PROFILE_ID)
        .itemIds(Set.of(itemId))
        .build();
  }
}
