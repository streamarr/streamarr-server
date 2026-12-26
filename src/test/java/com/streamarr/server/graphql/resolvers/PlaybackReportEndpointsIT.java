package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("Playback Report Endpoints Integration Tests")
class PlaybackReportEndpointsIT extends AbstractIntegrationTest {

  private static final String MEDIA =
      """
      query { playbackReport(id: "%s") {
        media {
          __typename
          ... on Movie { title selectedProfileState { profile { id } } }
          ... on Episode {
            title selectedProfileState { profile { id } }
            season { seasonNumber series { title selectedProfileState { profile { id } } } }
          }
        }
      } }
      """;
  private static final String MARK_READ =
      """
      mutation { markPlaybackReportRead(input: {playbackReportId: "%s"}) {
        playbackReport { readAt } userErrors { __typename }
      } }
      """;

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport auth;
  @Autowired private PlaybackReportRepository reports;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;

  private TestIdentity viewer;
  private TestIdentity admin;
  private Library library;

  @BeforeEach
  void createViewerAndServerAdmin() {
    viewer = auth.createIdentity();
    admin = auth.createAdminIdentity();
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
  }

  @AfterEach
  void deleteViewerAndServerAdmin() {
    auth.deleteIdentity(viewer);
    auth.deleteIdentity(admin);
  }

  @Test
  @DisplayName(
      "Should name a report's movie without an error when the ServerAdmin selected no Profile")
  void shouldNameAReportsMovieWithoutAnErrorWhenTheServerAdminSelectedNoProfile() throws Exception {
    var movie = movieRepository.saveAndFlush(MediaEntityFixture.movieWithFile(library));
    var report = shareFor(fileOf(movie.getFiles()));

    var response = execute(auth.accountBearer(admin), MEDIA.formatted(report));

    assertThat(response.has("errors")).as("%s", response).isFalse();
    assertThat(response.at("/data/playbackReport/media"))
        .isEqualTo(
            objectMapper.readTree(
                """
                {"__typename": "Movie", "title": "%s", "selectedProfileState": null}
                """
                    .formatted(movie.getTitle())));
  }

  @Test
  @DisplayName(
      "Should name a report's episode with its season and series when the ServerAdmin selected no"
          + " Profile")
  void shouldNameAReportsEpisodeWithItsSeasonAndSeriesWhenTheServerAdminSelectedNoProfile()
      throws Exception {
    var report = shareFor(fileOf(savedEpisode().getFiles()));

    var response = execute(auth.accountBearer(admin), MEDIA.formatted(report));

    assertThat(response.has("errors")).as("%s", response).isFalse();
    assertThat(response.at("/data/playbackReport/media"))
        .isEqualTo(
            objectMapper.readTree(
                """
                {
                  "__typename": "Episode", "title": "Pilot", "selectedProfileState": null,
                  "season": {
                    "seasonNumber": 2, "series": {"title": "A Series", "selectedProfileState": null}
                  }
                }
                """));
  }

  @Test
  @DisplayName("Should record the ServerAdmin when they mark a report read")
  void shouldRecordTheServerAdminWhenTheyMarkAReportRead() throws Exception {
    var report = shareFor(UUID.randomUUID());

    var response = execute(auth.accountBearer(admin), MARK_READ.formatted(report));

    assertThat(response.at("/data/markPlaybackReportRead/playbackReport/readAt").isString())
        .as("%s", response)
        .isTrue();
    assertThat(
            dsl.select(PLAYBACK_REPORT.LAST_MODIFIED_BY)
                .from(PLAYBACK_REPORT)
                .where(PLAYBACK_REPORT.ID.eq(report))
                .fetchSingle(PLAYBACK_REPORT.LAST_MODIFIED_BY))
        .isEqualTo(admin.account().getId());
  }

  @Test
  @DisplayName(
      "Should answer FORBIDDEN when the viewer who shared a report or a ServerAdmin's TV reads it")
  void shouldAnswerForbiddenWhenTheViewerWhoSharedAReportOrAServerAdminsTvReadsIt()
      throws Exception {
    var report = shareFor(UUID.randomUUID());

    for (var bearer : Set.of(auth.profileBearer(viewer), auth.deviceBoundProfileBearer(admin))) {
      for (var document :
          Set.of(
              MEDIA.formatted(report),
              MARK_READ.formatted(report),
              "query { playbackReports { edges { cursor } } }",
              "query { unreadPlaybackReportCount }")) {
        assertThat(execute(bearer, document).at("/errors/0/extensions/code").asString())
            .as(document)
            .isEqualTo("FORBIDDEN");
      }
    }
  }

  private UUID shareFor(UUID mediaFileId) {
    var report =
        newReportBuilder().profileId(viewer.profile().getId()).mediaFileId(mediaFileId).build();
    return transactionTemplate.execute(_ -> reports.save(report));
  }

  private Episode savedEpisode() {
    var series =
        seriesRepository.saveAndFlush(
            Series.builder().title("A Series").titleSort("A Series").library(library).build());
    var season =
        seasonRepository.saveAndFlush(
            Season.builder().seasonNumber(2).series(series).library(library).build());
    return episodeRepository.saveAndFlush(
        Episode.builder()
            .title("Pilot")
            .episodeNumber(3)
            .season(season)
            .library(library)
            .files(
                Set.of(
                    MediaFile.builder()
                        .libraryId(library.getId())
                        .status(MediaFileStatus.MATCHED)
                        .filename("pilot.mkv")
                        .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                        .build()))
            .build());
  }

  private static UUID fileOf(Set<MediaFile> files) {
    return files.iterator().next().getId();
  }

  private JsonNode execute(String bearer, String document) throws Exception {
    var body =
        mockMvc
            .perform(graphqlRequest(bearer, document))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(body);
  }
}
