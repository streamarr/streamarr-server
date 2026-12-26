package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackSubtitleBroadcasterFixture.broadcasterDeliveringAtOnce;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.auth.TokenClaims;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionMessages;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionAgainCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.SubtitleEventBridge;
import com.streamarr.server.services.streaming.playbacksession.SubtitleExtractionAnnouncer;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.TokenTestSupport;
import com.streamarr.subtitle.v1.SubtitleEvent;
import com.streamarr.subtitle.v1.SubtitleExtractionFinished;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("NATS Subtitle Events Integration Tests")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.main.allow-bean-definition-overriding=true")
@Import({
  PlaybackSubscriptionIT.StreamsWithoutAWorker.class,
  NatsSubtitleEventsIT.InlineSubtitleChecks.class,
  NatsSubtitleEventsIT.ToldPlaybackSessions.class
})
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsSubtitleEventsIT extends AbstractIntegrationTest {

  private static final String SUBTITLE_EVENTS = "streamarr.subtitle.events";
  private static final String FIELD = "playbackSubtitleExtractionFinished";
  private static final String TRACK_NAME = "Director's Commentary";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private ServerInstance serverInstance;
  @Autowired private FakeCreatingStreamingService streams;
  @Autowired private PlaybackSubscriptionIT.StoredExtractions storedExtractions;
  @Autowired private ToldPlaybackSessions told;
  @Autowired private ReplacementSubtitleTracks replacementTracks;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private SignedDecisionsService signedDecisions;
  @Autowired private AuthTokenProperties tokenProperties;
  @Autowired private UserAccountRepository accounts;
  private final List<NatsMessaging> otherInstances = new ArrayList<>();
  private final List<Movie> createdMovies = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> outsiders = new ArrayList<>();
  private AuthTestSupport.TestIdentity viewer;
  private Library library;
  private GraphQlHttpTestClient http;
  private Connection otherProcess;

  /**
   * Replaces the announcer with one that checks on the changing thread, so a playback session's
   * first check ends before its start returns and before a test stores its extraction.
   */
  @TestConfiguration(proxyBeanMethods = false)
  static class InlineSubtitleChecks {

    @Bean
    SubtitleExtractionAnnouncer subtitleExtractionAnnouncer(
        PlaybackSessionService playbackSessions,
        ReplacementSubtitleTracks replacementTracks,
        ApplicationEventPublisher eventPublisher,
        ContainedFailureMetrics containedFailures) {
      return SubtitleExtractionAnnouncer.builder()
          .playbackSessions(playbackSessions)
          .replacementTracks(replacementTracks)
          .eventPublisher(eventPublisher)
          .containedFailures(containedFailures)
          .checkExecutor(Runnable::run)
          .build();
    }
  }

  /** Records each playback session that the announcer tells, in the order it tells them. */
  @TestConfiguration(proxyBeanMethods = false)
  static class ToldPlaybackSessions {

    private final BlockingQueue<UUID> playbackSessionIds = new LinkedBlockingQueue<>();

    @EventListener
    void onTold(PlaybackSubtitleExtractionFinishedEvent notice) {
      playbackSessionIds.add(notice.playbackSessionId());
    }

    UUID next() throws InterruptedException {
      var playbackSessionId =
          playbackSessionIds.poll(NatsTraffic.BOUND.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(playbackSessionId)
          .as("a told playback session within %s", NatsTraffic.BOUND)
          .isNotNull();
      return playbackSessionId;
    }
  }

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherProcess() {
    streams.shapeSessions(session -> session);
    viewer = auth.createIdentity();
    library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    otherProcess = NatsServerContainer.shared().connect();
    var probed = startedPlayback();
    NatsTraffic.publishUntil(
        otherProcess,
        SUBTITLE_EVENTS,
        extractionFinished(UUID.randomUUID(), probed.mediaFileId()).toByteArray(),
        () -> told.playbackSessionIds.contains(probed.playbackSessionId()));
    told.playbackSessionIds.clear();
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    http.close();
    otherInstances.forEach(NatsMessaging::stop);
    otherProcess.close();
    outsiders.forEach(auth::deleteIdentity);
    auth.deleteIdentity(viewer);
    movies.deleteAll(createdMovies);
    libraries.delete(library);
  }

  @Test
  @DisplayName(
      "Should publish the media file and tell its local playback session once when its subtitle"
          + " extraction finishes on this server instance")
  void shouldPublishTheMediaFileAndTellItsLocalPlaybackSessionOnceWhenItsExtractionFinishesHere()
      throws InterruptedException {
    var finished = startedPlayback();
    var later = startedPlayback();
    var published = NatsTraffic.listen(otherProcess, SUBTITLE_EVENTS, SubtitleEvent.parser());

    events.publishEvent(new SubtitleExtractionFinishedEvent(finished.mediaFileId()));

    assertThat(published.through(extractionFinished(serverInstance.id(), finished.mediaFileId())))
        .isNotEmpty();
    assertThat(told.next()).isEqualTo(finished.playbackSessionId());
    otherProcess.publish(
        SUBTITLE_EVENTS, extractionFinished(UUID.randomUUID(), later.mediaFileId()).toByteArray());
    assertThat(told.next()).isEqualTo(later.playbackSessionId());
  }

  @Test
  @DisplayName(
      "Should deliver the stream session's replacement subtitle tracks to the playback's"
          + " subscriber when another server instance finishes the extraction")
  void
      shouldDeliverTheReplacementSubtitleTracksToThePlaybacksSubscriberWhenAnotherInstanceFinishes() {
    var readiness = startedPlayback();
    var started = startedPlayback();
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        FIELD, PlaybackSubscriptionIT.subscription(started.playbackSessionId().toString()));
    new ActiveSubscriptions(meterRegistry).awaitCount(FIELD, 1);
    var otherInstance = anotherServerInstance();
    NatsTraffic.publishUntil(
        () ->
            otherInstance.onSubtitleExtractionFinished(
                new SubtitleExtractionFinishedEvent(readiness.mediaFileId())),
        () -> told.playbackSessionIds.contains(readiness.playbackSessionId()));

    otherInstance.onSubtitleExtractionFinished(
        new SubtitleExtractionFinishedEvent(started.mediaFileId()));

    var delivered = socket.nextMessageFor(FIELD);
    assertThat(delivered.path("payload").has("errors")).as("errors in %s", delivered).isFalse();
    var playback = delivered.at("/payload/data/" + FIELD);
    assertThat(playback.path("id").asString()).isEqualTo(started.playbackSessionId().toString());
    var streamSession = playback.at("/currentFormatAttempt/streamSession");
    assertThat(streamSession.path("id").asString()).isEqualTo(started.streamSessionId().toString());
    assertThat(streamSession.path("replacementSubtitleTracks"))
        .singleElement()
        .satisfies(track -> assertThat(track.path("name").asString()).isEqualTo(TRACK_NAME));
  }

  @Test
  @DisplayName(
      "Should publish the playback session with its owner, its replacement subtitle tracks and no"
          + " playback token when its extraction finishes on this server instance")
  void shouldPublishThePlaybackSessionWithItsOwnerAndTracksWhenItsExtractionFinishesHere()
      throws InterruptedException {
    var started = startedPlayback();
    var published = subscribeToTheFinishedExtractionsOf(started.playbackSessionId());

    events.publishEvent(new SubtitleExtractionFinishedEvent(started.mediaFileId()));

    var message = nextMessageOf(published);
    var change = PlaybackSessionMessages.fromMessage(message);
    assertThat(change.owner()).isEqualTo(auth.profileIdentityOf(viewer).playbackAuthority());
    assertThat(streamSessionIdOf(change)).isEqualTo(started.streamSessionId());
    assertThat(change.replacementSubtitleTracks())
        .extracting(StreamSessionDetails.ReplacementSubtitleTrack::name)
        .containsExactly(TRACK_NAME);
    assertThat(message.toString()).doesNotContain("&t=");
  }

  // The announcer told a stream session that another one replaced before the notice was handled.
  // Both notices leave through one connection, so NATS hands them over in that order.
  @Test
  @DisplayName(
      "Should publish nothing for a finished extraction when the stream session that was told is no"
          + " longer the current one")
  void shouldPublishNothingWhenTheStreamSessionThatWasToldIsNoLongerTheCurrentOne()
      throws InterruptedException {
    var replaced = startedPlayback();
    var fence = startedPlayback();
    var published = subscribeTo("streamarr.playback.*.subtitles");

    events.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            replaced.playbackSessionId(), UUID.randomUUID()));
    events.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            fence.playbackSessionId(), fence.streamSessionId()));

    assertThat(subjectsThrough(published, finishedExtractionsSubjectOf(fence)))
        .isNotEmpty()
        .doesNotContain(finishedExtractionsSubjectOf(replaced));
  }

  @Test
  @DisplayName(
      "Should deliver the replacement subtitle tracks under the subscriber's own playback token"
          + " when the server instance that holds the playback session finishes its extraction")
  void shouldDeliverTheTracksUnderTheSubscribersOwnTokenWhenTheHolderFinishesTheExtraction() {
    var mediaFileId = subtitledFile();
    var holder = anotherHolder(anotherConnection(), noLanguagePreferences());
    var playbackSessionId = UUID.randomUUID();
    var playing = holder.play(startOf(playbackSessionId, mediaFileId));
    var socket = subscribeHereTo(playbackSessionId);

    holder.finishExtractionOf(mediaFileId);

    var playback = playbackIn(socket.nextMessageFor(FIELD));
    assertThat(playback.path("id").asString()).isEqualTo(playbackSessionId.toString());
    var streamSession = playback.at("/currentFormatAttempt/streamSession");
    assertThat(streamSession.path("id").asString())
        .isEqualTo(playing.getStreamSessionId().toString());
    assertThat(streamSession.path("replacementSubtitleTracks"))
        .singleElement()
        .satisfies(track -> assertThat(track.path("name").asString()).isEqualTo(TRACK_NAME));
    var streamUrl = streamSession.path("streamUrl").asString();
    assertThat(streamUrl)
        .startsWith(
            "/api/stream/%s/%s/multivariant.m3u8?ps=%s&t="
                .formatted(
                    playing.getStreamSessionId(),
                    signedDecisions.signedDecisionsOf(playing, SignedChoice.of(VideoQuality.AUTO)),
                    playbackSessionId));
    var token =
        TokenTestSupport.decode(streamUrl.substring(streamUrl.indexOf("&t=") + 3), tokenProperties);
    var subscriber = auth.profileIdentityOf(viewer).playbackAuthority();
    assertThat(token.getClaimAsString(TokenClaims.SESSION_ID))
        .isEqualTo(subscriber.authSessionId().toString());
    assertThat(token.getClaimAsString(TokenClaims.PROFILE_ID))
        .isEqualTo(subscriber.profileId().toString());
  }

  @Test
  @DisplayName(
      "Should deliver the finished extraction at the playback session's next change when reading"
          + " it to publish through NATS failed once")
  void shouldDeliverTheFinishedExtractionAtTheNextChangeWhenReadingItToPublishFailedOnce() {
    var mediaFileId = subtitledFile();
    var preferences = new PreferencesUnavailableOnce();
    var holder = anotherHolder(anotherConnection(), preferences);
    var playbackSessionId = UUID.randomUUID();
    var playing = holder.play(startOf(playbackSessionId, mediaFileId));
    var socket = subscribeHereTo(playbackSessionId);
    holder.finishExtractionOf(mediaFileId);

    holder.announcer().onPlaybackSessionChanged(new PlaybackSessionChangedEvent(playbackSessionId));

    var streamSession =
        playbackIn(socket.nextMessageFor(FIELD)).at("/currentFormatAttempt/streamSession");
    assertThat(streamSession.path("id").asString())
        .isEqualTo(playing.getStreamSessionId().toString());
    assertThat(streamSession.at("/replacementSubtitleTracks/0/name").asString())
        .isEqualTo(TRACK_NAME);
    assertThat(preferences.failed).isTrue();
  }

  // ADR 0119: another server instance rebuilds the same stream session from its signed decisions,
  // and its announcer has not told it.
  @Test
  @DisplayName(
      "Should deliver a stream session's finished extraction once and the next stream session's"
          + " too when another server instance holds the playback session after it moves")
  void shouldDeliverEachStreamSessionsFinishedExtractionOnceWhenThePlaybackSessionMoves()
      throws InterruptedException {
    var mediaFileId = subtitledFile();
    var holders = anotherConnection();
    var playbackSessionId = UUID.randomUUID();
    var first = anotherHolder(holders, noLanguagePreferences());
    var moved = first.play(startOf(playbackSessionId, mediaFileId));
    var socket = subscribeHereTo(playbackSessionId);
    var published = subscribeToTheFinishedExtractionsOf(playbackSessionId);
    first.finishExtractionOf(mediaFileId);
    var delivered = playbackIn(socket.nextMessageFor(FIELD));
    var second = anotherHolder(holders, noLanguagePreferences());
    var third = anotherHolder(holders, noLanguagePreferences());

    second.playAgain(startAgainOf(moved));
    second.finishExtractionOf(mediaFileId);
    var next = third.play(startOf(playbackSessionId, mediaFileId));
    third.finishExtractionOf(mediaFileId);

    assertThat(streamSessionIdsIn(published, 3))
        .as("the stream sessions that the holders published")
        .containsExactly(
            moved.getStreamSessionId(), moved.getStreamSessionId(), next.getStreamSessionId());
    assertThat(delivered.at("/currentFormatAttempt/streamSession/id").asString())
        .isEqualTo(moved.getStreamSessionId().toString());
    assertThat(
            playbackIn(socket.nextMessageFor(FIELD))
                .at("/currentFormatAttempt/streamSession/id")
                .asString())
        .isEqualTo(next.getStreamSessionId().toString());
  }

  @Test
  @DisplayName(
      "Should deliver nothing when someone else owns the playback session that another server"
          + " instance publishes under the subscribed ID")
  void shouldDeliverNothingWhenSomeoneElseOwnsThePlaybackSessionThatAHolderPublishes() {
    var mediaFileId = subtitledFile();
    var holders = anotherConnection();
    var playbackSessionId = UUID.randomUUID();
    var outsider = auth.createIdentity();
    outsiders.add(outsider);
    var outsidersHolder = anotherHolder(holders, noLanguagePreferences());
    outsidersHolder.play(startAs(outsider, playbackSessionId).mediaFileId(mediaFileId).build());
    var viewersHolder = anotherHolder(holders, noLanguagePreferences());
    var viewers = viewersHolder.play(startOf(playbackSessionId, mediaFileId));
    var socket = subscribeHereTo(playbackSessionId);

    outsidersHolder.finishExtractionOf(mediaFileId);
    viewersHolder.finishExtractionOf(mediaFileId);

    assertThat(
            playbackIn(socket.nextMessageFor(FIELD))
                .at("/currentFormatAttempt/streamSession/id")
                .asString())
        .isEqualTo(viewers.getStreamSessionId().toString());
  }

  @Test
  @DisplayName(
      "Should deliver the finished extraction that another server instance publishes only to its"
          + " owner's sign-in when another sign-in of the same Profile follows the same ID")
  void shouldDeliverAPublishedFinishedExtractionOnlyToItsOwnersSignInWhenAnotherSignInFollows() {
    var mediaFileId = subtitledFile();
    var holders = anotherConnection();
    var playbackSessionId = UUID.randomUUID();
    var anotherSignIn = auth.signInAgain(viewer);
    var viewersHolder = anotherHolder(holders, noLanguagePreferences());
    var viewers = viewersHolder.play(startOf(playbackSessionId, mediaFileId));
    var anotherSignInsHolder = anotherHolder(holders, noLanguagePreferences());
    var anotherSignIns =
        anotherSignInsHolder.play(
            startAs(anotherSignIn, playbackSessionId).mediaFileId(mediaFileId).build());
    var viewersSocket = subscribeHereTo(playbackSessionId);
    var anotherSignInsSocket = subscribeHereAs(anotherSignIn, playbackSessionId);

    viewersHolder.finishExtractionOf(mediaFileId);
    anotherSignInsHolder.finishExtractionOf(mediaFileId);

    assertThat(
            playbackIn(viewersSocket.nextMessageFor(FIELD))
                .at("/currentFormatAttempt/streamSession/id")
                .asString())
        .isEqualTo(viewers.getStreamSessionId().toString());
    assertThat(
            playbackIn(anotherSignInsSocket.nextMessageFor(FIELD))
                .at("/currentFormatAttempt/streamSession/id")
                .asString())
        .isEqualTo(anotherSignIns.getStreamSessionId().toString());
  }

  @Test
  @DisplayName(
      "Should end the operation with the refusal when its owner may no longer play as another"
          + " server instance publishes the finished extraction")
  void shouldEndTheOperationWithTheRefusalWhenTheOwnerMayNoLongerPlayAsAHolderPublishes() {
    var mediaFileId = subtitledFile();
    var holder = anotherHolder(anotherConnection(), noLanguagePreferences());
    var playbackSessionId = UUID.randomUUID();
    holder.play(startOf(playbackSessionId, mediaFileId));
    var socket = subscribeHereTo(playbackSessionId);
    var account = accounts.findById(viewer.account().getId()).orElseThrow();
    account.setEnabled(false);
    accounts.saveAndFlush(account);

    holder.finishExtractionOf(mediaFileId);

    var refusal = socket.nextMessageFor(FIELD);
    assertThat(refusal.path("type").asString()).isEqualTo("error");
    assertThat(refusal.at("/payload/0/extensions/code").asString())
        .isEqualTo("AUTHENTICATION_REQUIRED");
  }

  private Subscription subscribeToTheFinishedExtractionsOf(UUID playbackSessionId)
      throws InterruptedException {
    return subscribeTo(finishedExtractionsSubjectOf(playbackSessionId));
  }

  private Subscription subscribeTo(String subject) throws InterruptedException {
    var published = otherProcess.subscribe(subject);
    try {
      otherProcess.flush(NatsTraffic.BOUND);
    } catch (TimeoutException e) {
      throw new AssertionError(
          "NATS did not confirm the subscription within " + NatsTraffic.BOUND, e);
    }

    return published;
  }

  private static String finishedExtractionsSubjectOf(StartedPlayback playback) {
    return finishedExtractionsSubjectOf(playback.playbackSessionId());
  }

  private static String finishedExtractionsSubjectOf(UUID playbackSessionId) {
    return "streamarr.playback." + playbackSessionId + ".subtitles";
  }

  // Earlier tests' playback sessions may publish on the subjects too.
  private static List<String> subjectsThrough(Subscription published, String last)
      throws InterruptedException {
    var subjects = new ArrayList<String>();
    var deadline = System.nanoTime() + NatsTraffic.BOUND.toNanos();
    while (subjects.isEmpty() || !subjects.getLast().equals(last)) {
      var remaining = Duration.ofNanos(deadline - System.nanoTime());
      var message = remaining.isPositive() ? published.nextMessage(remaining) : null;
      assertThat(message).as("a message on %s within %s", last, NatsTraffic.BOUND).isNotNull();
      subjects.add(message.getSubject());
    }

    return subjects;
  }

  private static PlaybackSessionChanged nextMessageOf(Subscription published)
      throws InterruptedException {
    var message = published.nextMessage(NatsTraffic.BOUND);
    assertThat(message).as("a finished extraction within %s", NatsTraffic.BOUND).isNotNull();
    try {
      return PlaybackSessionChanged.parseFrom(message.getData());
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A message on the subject is not a playback session", e);
    }
  }

  private static List<UUID> streamSessionIdsIn(Subscription published, int count)
      throws InterruptedException {
    var streamSessionIds = new ArrayList<UUID>();
    for (var received = 0; received < count; received++) {
      streamSessionIds.add(
          streamSessionIdOf(PlaybackSessionMessages.fromMessage(nextMessageOf(published))));
    }

    return streamSessionIds;
  }

  private static UUID streamSessionIdOf(PlaybackSessionChange change) {
    if (change.details().currentFormatAttempt()
        instanceof PlaybackSessionDetails.FormatAttempt.Ready(var streamSession)) {
      return streamSession.id();
    }

    throw new AssertionError("A finished extraction of a playback session that is not ready");
  }

  // Another server instance has its own playback sessions, and this one plays nothing.
  private SubtitleEventBridge anotherServerInstance() {
    var otherNats = new NatsMessaging(new NatsProperties(NatsServerContainer.shared().url()));
    otherInstances.add(otherNats);
    var bridge =
        SubtitleEventBridge.builder()
            .nats(otherNats)
            .serverInstance(new ServerInstance())
            .announcer(
                SubtitleExtractionAnnouncer.builder()
                    .playbackSessions(
                        playbackServiceBuilder(new FakeCreatingStreamingService()).build())
                    .replacementTracks(replacementTracks)
                    .eventPublisher(_ -> {})
                    .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
                    .checkExecutor(Runnable::run)
                    .build())
            .build();
    otherNats.start();
    return bridge;
  }

  // Each stream session starts before its file's extraction is stored, as ADR 0097 describes.
  private StartedPlayback startedPlayback() {
    var mediaFileId = savedFile();
    var playbackSessionId = UUID.randomUUID().toString();
    var created =
        http.executeForPlaybackSession(
            auth.profileBearer(viewer),
            playbackSessionId,
            """
            mutation {
              createPlaybackSession(
                input: {
                  playbackSessionId: "%s"
                  mediaFileId: "%s", networkRoute: INTERNET
                  options: {subtitleLanguage: EN}
                  capabilities: %s
                }
              ) {
                playbackSession {
                  id
                  currentFormatAttempt {
                    ... on ReadyPlaybackFormatAttempt { streamSession { id } }
                  }
                }
              }
            }
            """
                .formatted(playbackSessionId, mediaFileId, PlaybackSubscriptionIT.CAPABILITIES));
    assertThat(created.path("errors").isMissingNode()).as("errors in %s", created).isTrue();
    var playback = created.at("/data/createPlaybackSession/playbackSession");
    storeTheExtractionOf(mediaFileId);
    return new StartedPlayback(
        UUID.fromString(playback.path("id").asString()),
        UUID.fromString(playback.at("/currentFormatAttempt/streamSession/id").asString()),
        mediaFileId);
  }

  private static SubtitleEvent extractionFinished(UUID serverInstanceId, UUID mediaFileId) {
    return SubtitleEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setSubtitleExtractionFinished(
            SubtitleExtractionFinished.newBuilder().setMediaFileId(mediaFileId.toString()))
        .build();
  }

  // The holder's announcer does not hear its playback sessions start, so the extraction is stored
  // before they start.
  private UUID subtitledFile() {
    var mediaFileId = savedFile();
    storeTheExtractionOf(mediaFileId);
    return mediaFileId;
  }

  private UUID savedFile() {
    var file =
        MediaFile.builder()
            .libraryId(library.getId())
            .filename(UUID.randomUUID() + ".mkv")
            .filepathUri("file:///media/subtitled-" + UUID.randomUUID() + ".mkv")
            .status(MediaFileStatus.MATCHED)
            .build();
    var movie =
        movies.saveAndFlush(
            Movie.builder()
                .title("Subtitled")
                .titleSort("Subtitled")
                .library(library)
                .files(Set.of(file))
                .build());
    createdMovies.add(movie);
    return movie.getFiles().iterator().next().getId();
  }

  private void storeTheExtractionOf(UUID mediaFileId) {
    storedExtractions.store(
        mediaFileId,
        SubtitleRendition.builder()
            .trackNumber(2)
            .position(3)
            .name(new RenditionName(TRACK_NAME, Set.of()))
            .languageTag(Optional.of("en"))
            .build());
  }

  private StartPlaybackSessionCommand startOf(UUID playbackSessionId, UUID mediaFileId) {
    return startAs(viewer, playbackSessionId).mediaFileId(mediaFileId).build();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder startAs(
      AuthTestSupport.TestIdentity caller, UUID playbackSessionId) {
    return startPlaybackBuilder()
        .playbackSessionId(playbackSessionId)
        .identity(auth.profileIdentityOf(caller));
  }

  // The stream session as another server instance rebuilds it from its signed decisions.
  private StartPlaybackSessionAgainCommand startAgainOf(StreamSession moved) {
    return StartPlaybackSessionAgainCommand.builder()
        .playbackSessionId(moved.getPlaybackSessionId())
        .identity(auth.profileIdentityOf(viewer))
        .streamSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(moved.getStreamSessionId()))
                .playbackSessionId(moved.getPlaybackSessionId())
                .mediaFileId(moved.getMediaFileId())
                .authority(moved.getAuthority())
                .options(moved.getOptions())
                .build())
        .build();
  }

  private GraphQlTransportWsTestClient subscribeHereTo(UUID playbackSessionId) {
    return subscribeHereAs(viewer, playbackSessionId);
  }

  // This server instance holds no playback session, so the operation follows the holder's. Each
  // socket of a test holds one operation, registered here and listening at the broker.
  private GraphQlTransportWsTestClient subscribeHereAs(
      AuthTestSupport.TestIdentity caller, UUID playbackSessionId) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(caller));
    sockets.add(socket);
    socket.subscribe(FIELD, finishedExtractionOf(playbackSessionId));
    new ActiveSubscriptions(meterRegistry).awaitCount(FIELD, sockets.size());
    var subject = finishedExtractionsSubjectOf(playbackSessionId);
    await()
        .atMost(NatsTraffic.BOUND)
        .until(() -> NatsServerContainer.shared().subscriptionsOn(subject) == 1);
    return socket;
  }

  private static String finishedExtractionOf(UUID playbackSessionId) {
    return """
    subscription {
      playbackSubtitleExtractionFinished(playbackSessionId: "%s") {
        id
        currentFormatAttempt {
          ... on ReadyPlaybackFormatAttempt {
            streamSession { id streamUrl replacementSubtitleTracks { name } }
          }
        }
      }
    }
    """
        .formatted(playbackSessionId);
  }

  private static JsonNode playbackIn(JsonNode message) {
    var payload = message.path("payload");
    assertThat(payload.has("errors")).as("errors in %s", message).isFalse();
    return payload.at("/data/" + FIELD);
  }

  // NATS lists a connection's subscription once it connects, and drops what it publishes before.
  // The holders that share a connection reach a subscriber in the order that they publish.
  private NatsMessaging anotherConnection() {
    var nats = new NatsMessaging(new NatsProperties(NatsServerContainer.shared().url()));
    otherInstances.add(nats);
    var connected = UUID.randomUUID();
    nats.listen(NatsSubject.playbackSubtitles(connected), _ -> {});
    nats.start();
    await()
        .atMost(NatsTraffic.BOUND)
        .until(() ->
            NatsServerContainer.shared().subscriptionsOn(finishedExtractionsSubjectOf(connected))
                == 1);
    return nats;
  }

  private Holder anotherHolder(NatsMessaging nats, PlaybackLanguagePreferences preferences) {
    var playbackSessions = playbackServiceBuilder(new FakeCreatingStreamingService()).build();
    var bridges = new StaticListableBeanFactory();
    bridges.addBean(
        "bridge",
        PlaybackSessionEventBridge.builder()
            .nats(nats)
            .serverInstance(new ServerInstance())
            .playbackSessions(playbackSessions)
            .signedDecisions(signedDecisions)
            .uploadBudget(UploadBudgetFixture.OFF)
            .replacementTracks(
                new ReplacementSubtitleTrackDetails(
                    replacementTracks,
                    new PreferredSubtitleTrack(mediaFiles, preferences, playbackSessions)))
            .meterRegistry(new SimpleMeterRegistry())
            .build());
    var listener =
        new PlaybackSubtitleEventListener(
            new FinishedSubtitleExtractions(
                broadcasterDeliveringAtOnce(),
                bridges.getBeanProvider(PlaybackSessionEventBridge.class),
                playbackSessions));
    return new Holder(
        playbackSessions,
        SubtitleExtractionAnnouncer.builder()
            .playbackSessions(playbackSessions)
            .replacementTracks(replacementTracks)
            .eventPublisher(notice ->
                listener.onPlaybackSubtitleExtractionFinished(
                    (PlaybackSubtitleExtractionFinishedEvent) notice))
            .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
            .checkExecutor(Runnable::run)
            .build());
  }

  private record Holder(
      PlaybackSessionService playbackSessions, SubtitleExtractionAnnouncer announcer) {

    private StreamSession play(StartPlaybackSessionCommand start) {
      return playing(acceptedPlayback(playbackSessions.start(start)).currentFormatAttempt());
    }

    private void playAgain(StartPlaybackSessionAgainCommand startAgain) {
      playbackSessions.startAgain(startAgain);
    }

    private void finishExtractionOf(UUID mediaFileId) {
      announcer.onSubtitleExtractionFinished(new SubtitleExtractionFinishedEvent(mediaFileId));
    }

    private static StreamSession playing(PlaybackFormatAttempt attempt) {
      if (attempt instanceof PlaybackFormatAttempt.Ready(var session)) {
        return session;
      }

      throw new AssertionError("The playback session started no stream session");
    }
  }

  // Fails the first read of the Profile's language preferences, as a database can. Only the read
  // that publishes the finished extraction reads them.
  private static final class PreferencesUnavailableOnce implements PlaybackLanguagePreferences {

    private final AtomicBoolean failed = new AtomicBoolean();

    @Override
    public LanguagePreference languagePreferenceFor(UUID profileId, MediaFile file) {
      if (failed.compareAndSet(false, true)) {
        throw new IllegalStateException("The database is unavailable");
      }

      return noLanguagePreferences().languagePreferenceFor(profileId, file);
    }
  }

  private record StartedPlayback(UUID playbackSessionId, UUID streamSessionId, UUID mediaFileId) {}
}
