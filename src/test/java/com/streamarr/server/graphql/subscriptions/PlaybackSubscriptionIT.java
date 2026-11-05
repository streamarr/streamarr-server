package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("Playback Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PlaybackSubscriptionIT.StreamsWithoutAWorker.class)
class PlaybackSubscriptionIT extends AbstractIntegrationTest {

  private static final String FIELD = "playbackSubtitleExtractionFinished";
  private static final String OPERATION = "subtitles";
  private static final String CHANGED = "playbackSessionChanged";
  private static final Duration CLEANUP_BOUND = Duration.ofSeconds(10);
  private static final String STATE =
      """
      id formatAttemptCount playbackChoice formatChange
      audioSelection { position chosenByViewer }
      trackSwitchFailure { track message }
      currentFormatAttempt {
        __typename
        ... on PendingPlaybackFormatAttempt { streamSessionId }
        ... on ReadyPlaybackFormatAttempt {
          streamSession { id ... on HlsStreamSession { mediaEndSeconds } }
        }
        ... on FailedPlaybackFormatAttempt { streamSessionId error { __typename } }
      }
      """;
  static final String CAPABILITIES =
      """
      {video: [{codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 41}], \
      maxBitDepth: 8, maxWidth: 1920, maxHeight: 1080, maxFrameRate: 60, compatibleBases: [SDR], \
      dolbyVisionProfiles: [], hdr10Plus: false, hls: true}], \
      audio: [{codec: AAC, maxChannels: 2, hls: true}], selectsAudioTrackInDirectPlay: false}\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private UserAccountRepository accounts;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private ApplicationEventPublisher eventPublisher;
  @Autowired private StoredExtractions storedExtractions;
  @Autowired private TransactionTemplate transactions;
  @Autowired private FakeCreatingStreamingService streams;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private SegmentStore segments;

  private final List<TestIdentity> identities = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<String> openPlaybacks = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private GraphQlHttpTestClient http;
  private TestIdentity viewer;

  /** Starts stream sessions without a worker and stores subtitle extractions without a file. */
  @TestConfiguration
  static class StreamsWithoutAWorker {

    @Bean
    @Primary
    FakeRuntimeStreamSessionRegistry fakeRegistry() {
      return new FakeRuntimeStreamSessionRegistry();
    }

    @Bean
    @Primary
    FakeCreatingStreamingService streamsWithoutAWorker(FakeRuntimeStreamSessionRegistry registry) {
      return new FakeCreatingStreamingService(registry);
    }

    @Bean
    @Primary
    StoredExtractions storedExtractions() {
      return new StoredExtractions();
    }
  }

  static final class StoredExtractions implements SubtitleRenditionSource {

    private final Map<UUID, StreamSessionSubtitles> byMediaFile = new ConcurrentHashMap<>();

    void store(UUID mediaFileId, SubtitleRendition textTrack) {
      byMediaFile.put(
          mediaFileId, StreamSessionSubtitles.of(UUID.randomUUID(), List.of(textTrack)));
    }

    @Override
    public StreamSessionSubtitles subtitlesOf(MediaFile mediaFile, MediaProbe probe) {
      return byMediaFile.getOrDefault(mediaFile.getId(), StreamSessionSubtitles.none());
    }
  }

  @BeforeEach
  void openClients() {
    streams.shapeSessions(session -> session);
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    viewer = authTestSupport.createIdentity();
    identities.add(viewer);
  }

  @AfterEach
  void releaseResources() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    activeSubscriptions.awaitNoneActive();
    var viewerBearer = authTestSupport.profileBearer(viewer);
    openPlaybacks.forEach(
        id -> http.executeForPlaybackSession(viewerBearer, id, destroyMutation(id)));
    http.close();
    identities.forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the playback session with its replacement subtitle tracks to its caller when"
          + " its file's subtitle extraction finishes")
  void shouldDeliverThePlaybackSessionWithItsReplacementSubtitleTracksWhenItsExtractionFinishes() {
    var mediaFileId = savedMovieFile();
    var playbackId = startPlayback(mediaFileId);
    var socket = subscribe(authTestSupport.profileBearer(viewer), playbackId);
    activeSubscriptions.awaitCount(FIELD, 1);

    finishExtraction(mediaFileId);

    var delivered = socket.nextMessageFor(OPERATION);
    var playback = delivered.at("/payload/data/" + FIELD);
    assertThat(delivered.path("type").asString()).isEqualTo("next");
    assertThat(playback.path("id").asString()).isEqualTo(playbackId);
    assertThat(playback.at("/currentFormatAttempt/streamSession/replacementSubtitleTracks"))
        .singleElement()
        .satisfies(track -> {
          assertThat(track.path("position").asInt()).isEqualTo(3);
          assertThat(track.path("name").asString()).isEqualTo("English");
          assertThat(track.path("language").asString()).isEqualTo("en");
          assertThat(track.path("forced").asBoolean()).isFalse();
          assertThat(track.path("preferred").asBoolean()).isTrue();
        });
  }

  // An outsider's delivery would start before the notice is broadcast again for the owner's later
  // operation, so that operation's message and the outsider's ping bound the wait for a message
  // that must not come.
  @ParameterizedTest(name = "{0}")
  @EnumSource(Outsider.class)
  @DisplayName(
      "Should deliver nothing to another caller, as for an id that no playback session has, when"
          + " the extraction of a playback session finishes")
  void shouldDeliverNothingToAnotherCallerAsForAnUnknownIdWhenAPlaybackSessionsExtractionFinishes(
      Outsider outsider) {
    var outsiderIdentity = outsider.of(authTestSupport, viewer);
    identities.add(outsiderIdentity);
    var mediaFileId = savedMovieFile();
    var playbackId = startPlayback(mediaFileId);
    var owner = subscribe(authTestSupport.profileBearer(viewer), playbackId);
    var outsiderSocket = subscribe(authTestSupport.profileBearer(outsiderIdentity), playbackId);
    outsiderSocket.subscribe("unknown", subscription(UUID.randomUUID().toString()));
    activeSubscriptions.awaitCount(FIELD, 3);

    finishExtraction(mediaFileId);
    var first = owner.nextMessageFor(OPERATION);
    var streamSessionId =
        first.at("/payload/data/" + FIELD + "/currentFormatAttempt/streamSession/id").asString();
    var ownersLaterOperation = subscribe(authTestSupport.profileBearer(viewer), playbackId);
    activeSubscriptions.awaitCount(FIELD, 4);
    eventPublisher.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            UUID.fromString(playbackId), UUID.fromString(streamSessionId)));
    var second = ownersLaterOperation.nextMessageFor(OPERATION);
    outsiderSocket.awaitSentMessagesHandled();

    assertThat(List.of(first, second))
        .allSatisfy(message ->
            assertThat(message.at("/payload/data/" + FIELD + "/id").asString())
                .isEqualTo(playbackId));
    assertThat(outsiderSocket.receivedMessages())
        .extracting(message -> message.path("type").asString())
        .containsExactly("connection_ack", "pong");
    assertThat(activeSubscriptions.count(FIELD)).isEqualTo(4);
  }

  enum Outsider {
    ANOTHER_HOUSEHOLD {
      @Override
      TestIdentity of(AuthTestSupport support, TestIdentity owner) {
        return support.createIdentity();
      }
    },
    ANOTHER_PROFILE_OF_THE_HOUSEHOLD {
      @Override
      TestIdentity of(AuthTestSupport support, TestIdentity owner) {
        return support.createHouseholdMemberIdentity(owner);
      }
    },
    ANOTHER_SIGN_IN_OF_THE_PROFILE {
      @Override
      TestIdentity of(AuthTestSupport support, TestIdentity owner) {
        return support.signInAgain(owner);
      }
    };

    abstract TestIdentity of(AuthTestSupport support, TestIdentity owner);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Should deliver pending then ready or failed when a failed copy needs an encode")
  void shouldDeliverPendingThenReadyOrFailedWhenAFailedCopyNeedsAnEncode(boolean refused) {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);
    if (refused) {
      streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    }

    var pending =
        pendingDuring(
            socket,
            () ->
                eventPublisher.publishEvent(
                    new VideoCopyOutputMismatchEvent(
                        registrationOf(stream),
                        UUID.randomUUID(),
                        StreamSession.defaultVariant())));
    var result = nextState(socket);
    assertThat(result).isEqualTo(currentState(id));
    var attempt = result.path("currentFormatAttempt");
    assertThat(result.path("formatAttemptCount").asInt()).isEqualTo(2);
    assertThat(attempt.path("__typename").asString())
        .isEqualTo(refused ? "FailedPlaybackFormatAttempt" : "ReadyPlaybackFormatAttempt");
    assertThat(attempt.at(refused ? "/streamSessionId" : "/streamSession/id").asString())
        .isEqualTo(pending)
        .isNotEqualTo(stream.toString());
  }

  @Test
  @DisplayName("Should deliver a new stream without spending a format attempt when hardware fails")
  void shouldDeliverANewStreamWithoutSpendingAFormatAttemptWhenHardwareFails() {
    streams.shapeSessions(session -> session.transcodeDecision(fullTranscodeDecision("h264")));
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);

    var pending =
        pendingDuring(
            socket,
            () ->
                eventPublisher.publishEvent(
                    new RequestedVariantHardwareEncoderFailedEvent(
                        registrationOf(stream), StreamSession.defaultVariant())));

    var continued = nextState(socket);
    assertThat(continued).isEqualTo(currentState(id));
    assertThat(continued.path("formatAttemptCount").asInt()).isOne();
    assertThat(continued.at("/currentFormatAttempt/streamSession/id").asString())
        .isEqualTo(pending)
        .isNotEqualTo(stream.toString());
  }

  // Hold the retired stream until the pending attempt reaches the socket.
  private String pendingDuring(GraphQlTransportWsTestClient socket, Runnable trigger) {
    var release = new CompletableFuture<Void>();
    streams.beforeNextEnd(() -> release.orTimeout(10, TimeUnit.SECONDS).join());
    try {
      trigger.run();
      var pending = nextState(socket).path("currentFormatAttempt");
      assertThat(pending.path("__typename").asString()).isEqualTo("PendingPlaybackFormatAttempt");
      return pending.path("streamSessionId").asString();
    } finally {
      release.complete(null);
    }
  }

  @Test
  @DisplayName("Should deliver the adopted stream when retiring the previous stream throws")
  void shouldDeliverTheAdoptedStreamWhenRetiringThePreviousStreamThrows() {
    var file = savedMovieFile();
    var id = startPlayback(file);
    var original = currentStream(id);
    var socket = observe(id);
    streams.failNextEnd(original);

    try {
      var response = switchToExtractedSubtitles(file, id, original);

      assertThat(response.path("errors"))
          .singleElement()
          .satisfies(error ->
              assertThat(error.at("/path/0").asString()).isEqualTo("switchPlaybackSubtitleTrack"));
      var adopted = currentState(id);
      assertThat(adopted.at("/currentFormatAttempt/streamSession/id").asString())
          .isNotEqualTo(original.toString());
      assertThat(nextState(socket)).isEqualTo(adopted);
    } finally {
      streams
          .findSession(original)
          .map(StreamSession::getRegistration)
          .ifPresent(streams::endStreamSession);
    }
  }

  @Test
  @DisplayName("Should deliver the return to the earlier subtitle choice when a switch fails")
  void shouldDeliverTheReturnToTheEarlierSubtitleChoiceWhenASwitchFails() {
    var file = savedMovieFile();
    var id = startPlayback(file);
    var original = currentStream(id);
    var socket = observe(id);

    var response = switchToExtractedSubtitles(file, id, original);
    assertThat(response.at("/data/switchPlaybackSubtitleTrack/userErrors"))
        .as(response.toString())
        .isEmpty();
    var switched = nextState(socket);
    assertThat(switched)
        .isEqualTo(response.at("/data/switchPlaybackSubtitleTrack/playbackSession"));
    var replacement = currentStream(id);
    assertThat(replacement).isNotEqualTo(original);
    streams.shapeSessions(session -> session);

    var pending = pendingDuring(socket, () -> fail(replacement));

    var returned = nextState(socket);
    assertThat(returned).isEqualTo(currentState(id));
    assertThat(returned.at("/trackSwitchFailure/track").asString()).isEqualTo("SUBTITLE");
    assertThat(returned.at("/currentFormatAttempt/streamSession/id").asString())
        .isEqualTo(pending)
        .isNotEqualTo(replacement.toString());
  }

  private JsonNode switchToExtractedSubtitles(UUID file, String id, UUID original) {
    finishExtraction(file);
    streams.shapeSessions(session -> session.subtitles(storedExtractions.byMediaFile.get(file)));
    var mutation =
        """
        mutation {
          switchPlaybackSubtitleTrack(input: {
            playbackSessionId: "%s", streamSessionId: "%s", subtitleTrackPosition: 3, positionSeconds: 0
          }) { playbackSession { %s } userErrors { __typename } }
        }
        """
            .formatted(id, original, STATE);
    return http.executeForPlaybackSession(authTestSupport.profileBearer(viewer), id, mutation);
  }

  @Test
  @DisplayName("Should deliver the viewer's audio selection when the same stream keeps playing")
  void shouldDeliverTheViewersAudioSelectionWhenTheSameStreamKeepsPlaying() {
    var probe =
        defaultProbeBuilder()
            .streams(
                List.of(
                    audioStreamBuilder("aac").index(1).build(),
                    audioStreamBuilder("aac").index(2).build()))
            .build();
    streams.shapeSessions(session -> session.mediaProbe(probe));
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);
    var mutation =
        """
        mutation {
          switchPlaybackAudioTrack(input: {
            playbackSessionId: "%s", streamSessionId: "%s", selection: {position: 1}, positionSeconds: 0
          }) { playbackSession { %s } }
        }
        """
            .formatted(id, stream, STATE);

    var response =
        http.executeForPlaybackSession(authTestSupport.profileBearer(viewer), id, mutation);

    var playing = response.at("/data/switchPlaybackAudioTrack/playbackSession");
    assertThat(playing.at("/audioSelection/position").asInt()).isOne();
    assertThat(playing.at("/audioSelection/chosenByViewer").asBoolean()).isTrue();
    assertThat(playing.at("/currentFormatAttempt/streamSession/id").asString())
        .isEqualTo(stream.toString());
    assertThat(nextState(socket)).isEqualTo(playing);
  }

  @Test
  @DisplayName("Should deliver the real end when a running copy runs short on the same stream")
  void shouldDeliverTheRealEndWhenARunningCopyRunsShortOnTheSameStream() {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);
    var registration = registrationOf(stream);
    var attempt = UUID.randomUUID();
    streams
        .findSession(stream)
        .orElseThrow()
        .setHandle(TranscodeHandle.remoteDispatch(attempt, TranscodeStatus.ACTIVE, 0));
    var completion =
        JobAttemptCompletedEvent.builder()
            .registration(registration)
            .jobAttemptId(attempt)
            .variantLabel(StreamSession.defaultVariant())
            .build();
    try {
      segments.acceptSegmentsOf(registration);
      segments.storeSegment(registration, SegmentNames.mediaSegmentName(0), new byte[] {1});
      eventPublisher.publishEvent(completion);
      eventPublisher.publishEvent(completion);

      var ended = currentState(id);
      assertThat(ended.at("/currentFormatAttempt/streamSession/mediaEndSeconds").asDouble())
          .isEqualTo(6.0);
      assertThat(currentStream(id)).isEqualTo(stream);
      assertThat(nextState(socket)).isEqualTo(ended);
      destroy(id);
      assertThat(socket.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
    } finally {
      segments.deleteSegmentsOf(registration);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should end the subscription of the closed playback session when the cleanup of its stream"
          + " session hangs")
  void shouldEndTheSubscriptionOfTheClosedPlaybackSessionWhenItsCleanupHangs(End end)
      throws Exception {
    var id = startPlayback(savedMovieFile());
    var stream = currentStream(id);
    var socket = observe(id);
    var cleanupMayEnd = new CountDownLatch(1);
    streams.beforeNextEnd(() -> awaitWithinTheBound(cleanupMayEnd));

    try (var ending = BoundedTask.start(() -> end.of(this, id, stream))) {
      assertThat(socket.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
      assertThat(ending.isDone()).as("the cleanup still hangs").isFalse();

      cleanupMayEnd.countDown();
      ending.await(CLEANUP_BOUND);
    }

    activeSubscriptions.awaitNoneActive();
  }

  private static void awaitWithinTheBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(CLEANUP_BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  enum End {
    RETENTION {
      @Override
      void of(PlaybackSubscriptionIT test, String playbackId, UUID stream) {
        endBySweep(
            test.streams, test.playbackSessions, test.streams.findSession(stream).orElseThrow());
      }
    },
    SHORT_DISK {
      @Override
      void of(PlaybackSubscriptionIT test, String playbackId, UUID stream) {
        var registration = test.streams.findSession(stream).orElseThrow().getRegistration();
        test.streams.evictSessionIfLastAccessedBefore(
            registration, Instant.MAX, test.playbackSessions.closeOf(registration));
      }
    },
    CLIENT_STOP {
      @Override
      void of(PlaybackSubscriptionIT test, String playbackId, UUID stream) {
        test.destroy(playbackId);
      }
    };

    abstract void of(PlaybackSubscriptionIT test, String playbackId, UUID stream);
  }

  @Test
  @DisplayName("Should discard the change when its transaction rolls back")
  void shouldDiscardTheChangeWhenItsTransactionRollsBack() {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);
    var change = new PlaybackSessionChangedEvent(UUID.fromString(id));

    transactions.executeWithoutResult(status -> {
      eventPublisher.publishEvent(change);
      status.setRollbackOnly();
    });
    fail(stream);

    assertThat(nextState(socket)).isEqualTo(currentState(id));
    destroy(id);
    assertThat(socket.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
  }

  @Test
  @DisplayName("Should skip activity updates when only the timeline and produced range move")
  void shouldSkipActivityUpdatesWhenOnlyTheTimelineAndProducedRangeMove() {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);

    eventPublisher.publishEvent(new StreamSessionTimelineReportedEvent(registrationOf(stream)));
    eventPublisher.publishEvent(
        new MediaSegmentStoredEvent(registrationOf(stream), "segment0.m4s"));
    eventPublisher.publishEvent(new RequestedVariantChangedEvent(registrationOf(stream)));
    fail(stream);

    assertThat(nextState(socket)).isEqualTo(currentState(id));
    destroy(id);
    assertThat(socket.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
  }

  @Test
  @DisplayName("Should deliver the current failure as data when a running stream fails")
  void shouldDeliverTheCurrentFailureAsDataWhenARunningStreamFails() {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    var stream = currentStream(id);

    fail(stream);

    var failed = nextState(socket);
    assertThat(failed.at("/currentFormatAttempt/error/__typename").asString())
        .isEqualTo("PlaybackInvalidSpecificationError");
    assertThat(failed).isEqualTo(currentState(id));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Outsider.class)
  @DisplayName("Should complete only the owner's operation when the observed playback session ends")
  void shouldCompleteOnlyTheOwnersOperationWhenTheObservedPlaybackSessionEnds(Outsider outsider) {
    var id = startPlayback(savedMovieFile());
    var other = startPlayback(savedMovieFile());
    var owner = observe(id);
    var stranger = outsider.of(authTestSupport, viewer);
    identities.add(stranger);
    var foreign = connect(authTestSupport.profileBearer(stranger));
    foreign.subscribe(CHANGED, changes(id));
    foreign.subscribe("unknown", changes(UUID.randomUUID().toString()));
    activeSubscriptions.awaitCount(CHANGED, 3);

    destroy(other);
    fail(currentStream(id));
    assertThat(nextState(owner)).isEqualTo(currentState(id));
    destroy(id);

    assertThat(owner.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
    activeSubscriptions.awaitCount(CHANGED, 2);
    foreign.awaitSentMessagesHandled();
    assertThat(foreign.receivedMessages())
        .extracting(message -> message.path("type").asString())
        .containsExactly("connection_ack", "pong");
    foreign.complete(CHANGED);
    foreign.complete("unknown");
    activeSubscriptions.awaitNoneActive();
  }

  @Test
  @DisplayName("Should release only the operation when the owner cancels on the shared socket")
  void shouldReleaseOnlyTheOperationWhenTheOwnerCancelsOnTheSharedSocket() {
    var id = startPlayback(savedMovieFile());
    var socket = observe(id);
    socket.subscribe(OPERATION, subscription(id));
    activeSubscriptions.awaitCount(FIELD, 1);

    socket.complete(CHANGED);
    activeSubscriptions.awaitCount(CHANGED, 0);
    fail(currentStream(id));
    destroy(id);
    socket.awaitSentMessagesHandled();

    assertThat(activeSubscriptions.count(FIELD)).isOne();
    assertThat(socket.receivedMessages())
        .extracting(message -> message.path("type").asString())
        .containsExactly("connection_ack", "pong");
  }

  @Test
  @DisplayName("Should refuse a malformed id when registering for playback changes")
  void shouldRefuseAMalformedIdWhenRegisteringForPlaybackChanges() {
    assertRefused(authTestSupport.profileBearer(viewer), "invalid", "INVALID_INPUT");
  }

  @Test
  @DisplayName("Should refuse a playback operation when the token has no selected Profile")
  void shouldRefuseAPlaybackOperationWhenTheTokenHasNoSelectedProfile() {
    assertRefused(
        authTestSupport.accountBearer(viewer), UUID.randomUUID().toString(), "PROFILE_REQUIRED");
  }

  private void assertRefused(String bearer, String id, String code) {
    var socket = connect(bearer);
    socket.subscribe(CHANGED, changes(id));

    var refusal = socket.nextMessageFor(CHANGED);
    assertThat(refusal.path("type").asString()).isEqualTo("next");
    assertThat(refusal.at("/payload/errors/0/extensions/code").asString()).isEqualTo(code);
    assertThat(socket.nextMessageFor(CHANGED).path("type").asString()).isEqualTo("complete");
    activeSubscriptions.awaitNoneActive();
  }

  @Test
  @DisplayName("Should refuse the next delivery when the owner's account is disabled")
  void shouldRefuseTheNextDeliveryWhenTheOwnersAccountIsDisabled() {
    var id = startPlayback(savedMovieFile());
    var stream = currentStream(id);
    var bearer = authTestSupport.profileBearer(viewer);
    var socket = observe(id);
    var account = accounts.findById(viewer.account().getId()).orElseThrow();
    account.setEnabled(false);
    accounts.saveAndFlush(account);

    fail(stream);

    var error = socket.nextMessageFor(CHANGED);
    assertThat(error.path("type").asString()).isEqualTo("error");
    assertThat(error.at("/payload/0/extensions/code").asString())
        .isEqualTo("AUTHENTICATION_REQUIRED");
    activeSubscriptions.awaitNoneActive();
    socket.awaitSentMessagesHandled();
    assertRefused(bearer, id, "AUTHENTICATION_REQUIRED");
  }

  private void destroy(String id) {
    var response =
        http.executeForPlaybackSession(
            authTestSupport.profileBearer(viewer), id, destroyMutation(id));
    assertThat(response.at("/data/destroyPlaybackSession/playbackSessionId").asString())
        .isEqualTo(id);
    openPlaybacks.remove(id);
  }

  private StreamSessionRegistration registrationOf(UUID stream) {
    return streams.findSession(stream).orElseThrow().getRegistration();
  }

  private void fail(UUID stream) {
    eventPublisher.publishEvent(
        TerminalTranscodeFailureEvent.builder()
            .registration(registrationOf(stream))
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  private GraphQlTransportWsTestClient observe(String id) {
    var socket = connect(authTestSupport.profileBearer(viewer));
    socket.subscribe(CHANGED, changes(id));
    activeSubscriptions.awaitCount(CHANGED, 1);
    return socket;
  }

  private static String changes(String id) {
    return """
    subscription { playbackSessionChanged(playbackSessionId: "%s") { %s } }
    """
        .formatted(id, STATE);
  }

  private JsonNode currentState(String id) {
    var query =
        """
        query { playbackSession(id: "%s") { %s } }
        """
            .formatted(id, STATE);
    var response = http.executeForPlaybackSession(authTestSupport.profileBearer(viewer), id, query);
    assertThat(response.has("errors")).as("errors in %s", response).isFalse();
    return response.at("/data/playbackSession");
  }

  private UUID currentStream(String id) {
    return UUID.fromString(
        currentState(id).at("/currentFormatAttempt/streamSession/id").asString());
  }

  private static JsonNode nextState(GraphQlTransportWsTestClient socket) {
    var next = socket.nextMessageFor(CHANGED);
    assertThat(next.path("type").asString()).isEqualTo("next");
    assertThat(next.path("payload").has("errors")).as("errors in %s", next).isFalse();
    return next.at("/payload/data/" + CHANGED);
  }

  private void finishExtraction(UUID mediaFileId) {
    storedExtractions.store(
        mediaFileId,
        SubtitleRendition.builder()
            .trackNumber(2)
            .position(3)
            .name(new RenditionName("English", Set.of()))
            .languageTag(Optional.of("en"))
            .build());
    eventPublisher.publishEvent(new SubtitleExtractionFinishedEvent(mediaFileId));
  }

  private GraphQlTransportWsTestClient subscribe(String bearer, String playbackId) {
    var socket = connect(bearer);
    socket.subscribe(OPERATION, subscription(playbackId));
    return socket;
  }

  private GraphQlTransportWsTestClient connect(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    return socket;
  }

  static String subscription(String playbackId) {
    return """
    subscription {
      playbackSubtitleExtractionFinished(playbackSessionId: "%s") {
        id
        currentFormatAttempt {
          ... on ReadyPlaybackFormatAttempt {
            streamSession { id replacementSubtitleTracks { position name language forced preferred } }
          }
        }
      }
    }
    """
        .formatted(playbackId);
  }

  private String startPlayback(UUID mediaFileId) {
    var playbackSessionId = UUID.randomUUID().toString();
    var created =
        http.executeForPlaybackSession(
            authTestSupport.profileBearer(viewer),
            playbackSessionId,
            createMutation(playbackSessionId, mediaFileId));
    assertThat(created.path("errors").isMissingNode()).as("errors in %s", created).isTrue();
    var playbackId = created.at("/data/createPlaybackSession/playbackSession/id").asString();
    assertThat(playbackId).as("playback session id in %s", created).isNotBlank();
    openPlaybacks.add(playbackId);
    return playbackId;
  }

  private UUID savedMovieFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movieRepository.saveAndFlush(
            Movie.builder()
                .title("A Trip to the Moon")
                .titleSort("Trip to the Moon")
                .library(library)
                .files(
                    Set.of(
                        MediaFile.builder()
                            .libraryId(library.getId())
                            .filename(UUID.randomUUID() + ".mkv")
                            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                            .status(MediaFileStatus.MATCHED)
                            .build()))
                .build());
    return movie.getFiles().iterator().next().getId();
  }

  private static String createMutation(String playbackSessionId, UUID mediaFileId) {
    return """
    mutation {
      createPlaybackSession(
        input: {
          playbackSessionId: "%s", mediaFileId: "%s", networkRoute: INTERNET, options: {subtitleLanguage: EN}
          capabilities: %s
        }
      ) {
        playbackSession { id }
      }
    }
    """
        .formatted(playbackSessionId, mediaFileId, CAPABILITIES);
  }

  private static String destroyMutation(String playbackId) {
    return """
    mutation {
      destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
    }
    """
        .formatted(playbackId);
  }
}
