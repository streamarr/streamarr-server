package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@Tag("IntegrationTest")
@DisplayName("Playback Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PlaybackSubscriptionIT.StreamsWithoutAWorker.class)
class PlaybackSubscriptionIT extends AbstractIntegrationTest {

  private static final String FIELD = "playbackSubtitleExtractionFinished";
  private static final String OPERATION = "subtitles";
  private static final String CAPABILITIES =
      """
      {video: [{codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 41}], \
      maxBitDepth: 8, maxWidth: 1920, maxHeight: 1080, maxFrameRate: 60, compatibleBases: [SDR], \
      dolbyVisionProfiles: [], hdr10Plus: false, hls: true}], \
      audio: [{codec: AAC, maxChannels: 2, hls: true}], selectsAudioTrackInDirectPlay: false}""";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private ApplicationEventPublisher eventPublisher;
  @Autowired private StoredExtractions storedExtractions;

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
    StreamingService streamsWithoutAWorker() {
      return new FakeCreatingStreamingService();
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
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    viewer = authTestSupport.createIdentity();
    identities.add(viewer);
  }

  @AfterEach
  void releaseResources() {
    var viewerBearer = authTestSupport.profileBearer(viewer);
    openPlaybacks.forEach(id -> http.execute(viewerBearer, destroyMutation(id)));
    sockets.forEach(GraphQlTransportWsTestClient::close);
    http.close();
    activeSubscriptions.awaitNoneActive();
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
        .satisfies(
            track -> {
              assertThat(track.path("position").asInt()).isEqualTo(3);
              assertThat(track.path("name").asString()).isEqualTo("English");
              assertThat(track.path("language").asString()).isEqualTo("en");
              assertThat(track.path("forced").asBoolean()).isFalse();
              assertThat(track.path("preferred").asBoolean()).isTrue();
            });
  }

  // An outsider's delivery would start before the owner's second one is broadcast, so the owner's
  // second message and the outsider's ping bound the wait for a message that must not come.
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
    eventPublisher.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            UUID.fromString(playbackId), UUID.fromString(streamSessionId)));
    var second = owner.nextMessageFor(OPERATION);
    outsiderSocket.awaitSentMessagesHandled();

    assertThat(List.of(first, second))
        .allSatisfy(
            message ->
                assertThat(message.at("/payload/data/" + FIELD + "/id").asString())
                    .isEqualTo(playbackId));
    assertThat(outsiderSocket.receivedMessages())
        .extracting(message -> message.path("type").asString())
        .containsExactly("connection_ack", "pong");
    assertThat(activeSubscriptions.count(FIELD)).isEqualTo(3);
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

  private static String subscription(String playbackId) {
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
    var created = http.execute(authTestSupport.profileBearer(viewer), createMutation(mediaFileId));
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

  private static String createMutation(UUID mediaFileId) {
    return """
        mutation {
          createPlaybackSession(
            input: {mediaFileId: "%s", options: {subtitleLanguage: EN}, capabilities: %s}
          ) {
            playbackSession { id }
          }
        }
        """
        .formatted(mediaFileId, CAPABILITIES);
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
