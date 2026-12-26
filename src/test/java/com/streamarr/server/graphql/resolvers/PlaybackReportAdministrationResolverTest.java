package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.everyDeclaredValueBuilder;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackReportFixture.decidedPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackReportFixture.messageOf;
import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.fixtures.PlaybackReportFixture.videoCopyDecisionBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.everyFigureBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownDisplayBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownFiguresBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakePlaybackReportRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dataloaders.MediaOfFilesDataLoader;
import com.streamarr.server.graphql.mutation.playbackreport.SharePlaybackReportInput;
import com.streamarr.server.graphql.mutation.streaming.ClientCapabilityDeclarationInput;
import com.streamarr.server.services.mediafile.MediaOfFiles;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.playbackreport.PlaybackReportAdministrationService;
import com.streamarr.server.services.playbackreport.PlaybackReportList;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(
    classes = {
      PlaybackReportAdministrationResolver.class,
      MediaOfFilesDataLoader.class,
      PaginationService.class,
      PositionCursorCodec.class,
      RelayConnectionAdapter.class,
      JacksonAutoConfiguration.class,
      StreamarrDataFetcherExceptionHandler.class,
      PlaybackReportAdministrationResolverTest.FakePlaybackReports.class
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@DisplayName("Playback Report Administration Resolver Tests")
class PlaybackReportAdministrationResolverTest {

  private static final Instant SHARED_AT = Instant.parse("2026-11-04T20:00:00Z");
  private static final Instant NOW = Instant.parse("2026-11-04T21:30:00Z");
  private static final String REPORT_FIELDS =
      """
      id sharedAt readAt profileId profileName playbackSessionId streamSessionId mediaFileId note
      requestedChoice playbackChoice formatChange
      decisions { formatAttempt streamSessionId reasons video { delivery source { codec width } } }
      """;
  private static final String PLAYER =
      """
      player {
        qualityStep { number count height bitrate }
        observedBitrate bufferSeconds droppedFrames stalls resolution { width height } videoCodec hdrMode
        audio {
          codec channels channelLayout { floorChannels lowFrequencyChannels heightChannels } dolbyAtmos
        }
        display {
          width height hdrMode refreshRate dynamicRangeMatched frameRateMatched matchContentEnabled
        }
        audioOutput { route channels }
        screen { width height pixelRatio hdr }
        browser { name version }
      }
      """;
  private static final String CAPABILITY_DECLARATION =
      """
      capabilityDeclaration {
        video {
          codecFamily codecProfiles { profile maxLevel } maxBitDepth maxWidth maxHeight maxFrameRate
          compatibleBases dolbyVisionProfiles { profile maxLevel } hdr10Plus hls directPlayContainers
          directPlaySampleEntries
        }
        audio { codec maxChannels hls directPlayContainers minBlockSize }
        selectsAudioTrackInDirectPlay subtitleLayerFormats
      }
      """;

  @Autowired private DgsQueryExecutor executor;
  @Autowired private ObjectMapper mapper;
  @Autowired private FakeAuthorizationService authorization;
  @Autowired private FakePlaybackReportRepository repository;
  @Autowired private FakeMediaFileRepository mediaFiles;
  @Autowired private FakeMovieRepository movies;

  @TestConfiguration
  static class FakePlaybackReports {

    @Bean
    FakeAuthorizationService authorizationService() {
      return new FakeAuthorizationService(
          AuthenticatedIdentityFixture.accountScopedBuilder().build());
    }

    @Bean
    FakePlaybackReportRepository playbackReportRepository() {
      return new FakePlaybackReportRepository();
    }

    @Bean
    FakeMediaFileRepository mediaFileRepository() {
      return new FakeMediaFileRepository();
    }

    @Bean
    FakeMovieRepository movieRepository() {
      return new FakeMovieRepository();
    }

    @Bean
    MediaOfFiles mediaOfFiles(FakeMediaFileRepository mediaFiles, FakeMovieRepository movies) {
      return new MediaOfFiles(mediaFiles, movies, new FakeEpisodeRepository());
    }

    @Bean
    PlaybackReportAdministrationService playbackReportAdministrationService(
        FakeAuthorizationService authorizationService, FakePlaybackReportRepository repository) {
      return new PlaybackReportAdministrationService(
          authorizationService,
          repository,
          new PlaybackReportList(repository),
          Clock.fixed(NOW, ZoneOffset.UTC),
          new CapturingEventPublisher());
    }
  }

  @BeforeEach
  void allowEveryCaller() {
    authorization.allowAll();
  }

  @Test
  @DisplayName(
      "Should return what the viewer shared and the server decided when a report is opened")
  void shouldReturnWhatTheViewerSharedAndTheServerDecidedWhenAReportIsOpened() {
    var decision = videoCopyDecisionBuilder().build();
    var decided =
        decidedPlaybackBuilder()
            .requestedChoice(VideoQuality.ORIGINAL)
            .playbackChoice(VideoQuality.AUTO)
            .formatChange(Optional.of(PlaybackFormatChange.COPY_FAILED))
            .decisions(List.of(decision))
            .build();
    var shared =
        newReportBuilder()
            .sharedAt(SHARED_AT)
            .note(Optional.of("Stutters."))
            .decidedPlayback(messageOf(decided))
            .build();
    var id = repository.save(shared);

    var report = opened(id, REPORT_FIELDS);

    assertThat(report)
        .isEqualTo(
            mapper.readTree(
                """
                {
                  "id": "%s", "sharedAt": "2026-11-04T20:00:00Z", "readAt": null,
                  "profileId": "%s", "profileName": "Profile", "playbackSessionId": "%s",
                  "streamSessionId": "%s", "mediaFileId": "%s", "note": "Stutters.",
                  "requestedChoice": "ORIGINAL", "playbackChoice": "AUTO",
                  "formatChange": "COPY_FAILED",
                  "decisions": [{
                    "formatAttempt": 1, "streamSessionId": "%s", "reasons": ["DOLBY_VISION_NOT_DECLARED"],
                    "video": {"delivery": "COPY", "source": {"codec": "hevc", "width": 3840}}
                  }]
                }
                """
                    .formatted(
                        id,
                        shared.profileId(),
                        shared.playbackSessionId(),
                        shared.streamSessionId(),
                        shared.mediaFileId(),
                        decision.streamSessionId())));
  }

  @Test
  @DisplayName("Should return every figure and declared value when the report holds them all")
  void shouldReturnEveryFigureAndDeclaredValueWhenTheReportHoldsThemAll() {
    var figures = everyFigureBuilder().build();
    var declaration = everyDeclaredValueBuilder().build();
    var id =
        repository.save(
            newReportBuilder()
                .player(figures)
                .capabilityDeclaration(Optional.of(declaration))
                .build());

    var report = opened(id, PLAYER + CAPABILITY_DECLARATION);

    assertThat(sentAsInput(report.path("player")).toFigures()).isEqualTo(figures);
    assertThat(
            mapper
                .convertValue(
                    report.path("capabilityDeclaration"), ClientCapabilityDeclarationInput.class)
                .toDeclaration())
        .isEqualTo(declaration);
  }

  @Test
  @DisplayName("Should return null for each value that the report does not hold")
  void shouldReturnNullForEachValueThatTheReportDoesNotHold() {
    var figures =
        unknownFiguresBuilder()
            .audio(
                Optional.of(
                    PlayerAudio.builder()
                        .codec("eac3")
                        .channels(OptionalInt.empty())
                        .channelLayout(Optional.empty())
                        .dolbyAtmos(Optional.empty())
                        .build()))
            .display(Optional.of(unknownDisplayBuilder().build()))
            .audioOutput(Optional.of(new PlayerAudioOutput("HDMI", OptionalInt.empty())))
            .build();
    var id =
        repository.save(
            newReportBuilder().player(figures).capabilityDeclaration(Optional.empty()).build());

    var report = opened(id, "note formatChange " + PLAYER + CAPABILITY_DECLARATION);

    assertThat(report)
        .isEqualTo(
            mapper.readTree(
                """
                {
                  "note": null, "formatChange": null,
                  "player": {
                    "qualityStep": null, "observedBitrate": null, "bufferSeconds": null,
                    "droppedFrames": null, "stalls": null, "resolution": null, "videoCodec": null,
                    "hdrMode": null,
                    "audio": {"codec": "eac3", "channels": null, "channelLayout": null, "dolbyAtmos": null},
                    "display": {
                      "width": null, "height": null, "hdrMode": null, "refreshRate": null,
                      "dynamicRangeMatched": null, "frameRateMatched": null, "matchContentEnabled": null
                    },
                    "audioOutput": {"route": "HDMI", "channels": null},
                    "screen": null, "browser": null
                  },
                  "capabilityDeclaration": null
                }
                """));
  }

  @Test
  @DisplayName("Should read the media files once when a page names the movie of each report")
  void shouldReadTheMediaFilesOnceWhenAPageNamesTheMovieOfEachReport() {
    var dune = shareFor(fileOf("Dune"), SHARED_AT);
    var heat = shareFor(fileOf("Heat"), SHARED_AT.minusSeconds(1));
    var unmatched =
        shareFor(
            mediaFiles.save(MediaFile.builder().status(MediaFileStatus.UNMATCHED).build()).getId(),
            SHARED_AT.minusSeconds(2));
    var removed = shareFor(UUID.randomUUID(), SHARED_AT.minusSeconds(3));

    var page =
        execute(
            """
            query { playbackReports { edges { node { id media { ... on Movie { title } } } } } }
            """);

    assertThat(page.path("edges"))
        .extracting(edge -> edge.path("node").toString())
        .containsExactly(
            "{\"id\":\"%s\",\"media\":{\"title\":\"Dune\"}}".formatted(dune),
            "{\"id\":\"%s\",\"media\":{\"title\":\"Heat\"}}".formatted(heat),
            "{\"id\":\"%s\",\"media\":null}".formatted(unmatched),
            "{\"id\":\"%s\",\"media\":null}".formatted(removed));
    assertThat(mediaFiles.findAllByIdReads()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should give the edges ascending order keys when the list is newest first")
  void shouldGiveTheEdgesAscendingOrderKeysWhenTheListIsNewestFirst() {
    shareFor(UUID.randomUUID(), SHARED_AT.minusSeconds(1));
    shareFor(UUID.randomUUID(), SHARED_AT);
    shareFor(UUID.randomUUID(), SHARED_AT.minusSeconds(2));

    var page = execute("query { playbackReports(first: 3) { edges { orderKey } } }");

    assertThat(page.path("edges").valueStream().map(edge -> edge.path("orderKey").asString()))
        .hasSize(3)
        .isSorted();
  }

  @Test
  @DisplayName("Should continue the list from a cursor when a page holds a part of the reports")
  void shouldContinueTheListFromACursorWhenAPageHoldsAPartOfTheReports() {
    var newest = shareFor(UUID.randomUUID(), SHARED_AT);
    var older = shareFor(UUID.randomUUID(), SHARED_AT.minusSeconds(1));
    var oldest = shareFor(UUID.randomUUID(), SHARED_AT.minusSeconds(2));

    var first = page("first: 2");
    var next =
        page("first: 2, after: \"%s\"".formatted(first.at("/pageInfo/endCursor").asString()));

    assertThat(idsOf(first)).containsExactly(newest.toString(), older.toString());
    assertThat(first.at("/pageInfo/hasNextPage").asBoolean()).isTrue();
    assertThat(idsOf(next)).containsExactly(oldest.toString());
    assertThat(next.at("/pageInfo/hasNextPage").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("Should return the report as read and count it no more when it is marked read")
  void shouldReturnTheReportAsReadAndCountItNoMoreWhenItIsMarkedRead() {
    var id = shareFor(UUID.randomUUID(), SHARED_AT);
    shareFor(UUID.randomUUID(), SHARED_AT);

    var payload = markRead(id.toString());

    assertThat(payload.at("/playbackReport/readAt").asString()).isEqualTo(NOW.toString());
    assertThat(payload.path("userErrors").size()).isZero();
    assertThat(execute("query { unreadPlaybackReportCount }").asInt()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should return no report when none has the ID")
  void shouldReturnNoReportWhenNoneHasTheId() {
    assertThat(opened(UUID.randomUUID(), "id").isNull()).isTrue();
  }

  @Test
  @DisplayName("Should return the not found error when no report has the ID to mark")
  void shouldReturnTheNotFoundErrorWhenNoReportHasTheIdToMark() {
    var payload = markRead(UUID.randomUUID().toString());

    assertThat(payload)
        .isEqualTo(
            mapper.readTree(
                """
                {
                  "playbackReport": null,
                  "userErrors": [{
                    "__typename": "PlaybackReportNotFoundError",
                    "message": "This report no longer exists.", "inputPath": ["playbackReportId"]
                  }]
                }
                """));
  }

  @Test
  @DisplayName("Should return the invalid ID error when the ID to mark is malformed")
  void shouldReturnTheInvalidIdErrorWhenTheIdToMarkIsMalformed() {
    var payload = markRead("no-id");

    assertThat(payload)
        .isEqualTo(
            mapper.readTree(
                """
                {
                  "playbackReport": null,
                  "userErrors": [{
                    "__typename": "InvalidIdError",
                    "message": "Enter a valid ID.", "inputPath": ["playbackReportId"]
                  }]
                }
                """));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "query { playbackReports { edges { cursor } } }",
        "query { playbackReport(id: \"00000000-0000-0000-0000-000000000001\") { id } }",
        "query { unreadPlaybackReportCount }",
        "mutation { markPlaybackReportRead("
            + "input: {playbackReportId: \"00000000-0000-0000-0000-000000000001\"}"
            + ") { userErrors { __typename } } }"
      })
  @DisplayName("Should answer FORBIDDEN when the caller is no ServerAdmin")
  void shouldAnswerForbiddenWhenTheCallerIsNoServerAdmin(String document) {
    authorization.denyAll();

    var response = mapper.<JsonNode>valueToTree(executor.execute(document).toSpecification());

    assertThat(response.at("/errors/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
  }

  private UUID fileOf(String title) {
    var movie = movies.save(Movie.builder().title(title).build());
    return mediaFiles.save(buildMatchedMediaFile(movie.getId())).getId();
  }

  private UUID shareFor(UUID mediaFileId, Instant sharedAt) {
    NewPlaybackReport report =
        newReportBuilder().mediaFileId(mediaFileId).sharedAt(sharedAt).build();
    return repository.save(report);
  }

  private SharePlaybackReportInput.PlayerFiguresInput sentAsInput(JsonNode player) {
    return mapper.convertValue(player, SharePlaybackReportInput.PlayerFiguresInput.class);
  }

  private static List<String> idsOf(JsonNode page) {
    return page.path("edges").valueStream().map(edge -> edge.at("/node/id").asString()).toList();
  }

  private JsonNode page(String arguments) {
    return execute(
        """
        query { playbackReports(%s) { edges { node { id } } pageInfo { hasNextPage endCursor } } }
        """
            .formatted(arguments));
  }

  private JsonNode opened(UUID id, String fields) {
    return execute("query { playbackReport(id: \"%s\") { %s } }".formatted(id, fields));
  }

  private JsonNode markRead(String playbackReportId) {
    return execute(
        """
        mutation { markPlaybackReportRead(input: {playbackReportId: "%s"}) {
          playbackReport { readAt }
          userErrors {
            __typename
            ... on MutationError { message }
            ... on InputMutationError { inputPath }
          }
        } }
        """
            .formatted(playbackReportId));
  }

  /** What the document's only root field returns. */
  private JsonNode execute(String document) {
    var response = mapper.<JsonNode>valueToTree(executor.execute(document).toSpecification());
    assertThat(response.has("errors")).as("%s", response).isFalse();
    return response.path("data").valueStream().findFirst().orElseThrow();
  }
}
