package com.streamarr.server.services.watchprogress;

import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static com.streamarr.server.fixtures.PaginationFixture.rowsAfter;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.support.AnalyzedSelects;
import com.streamarr.server.support.AuthTestSupport;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Transactional
@Tag("IntegrationTest")
class ContinueWatchingPaginationWorkIT extends AbstractIntegrationTest {
  @Autowired private ContinueWatchingService service;
  @Autowired private AuthTestSupport identities;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private SessionProgressRepository progress;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DSLContext dsl;
  @Autowired private ObjectMapper mapper;

  @Test
  @DisplayName("Should bound a continuation query to the selected Profile's progress")
  void shouldBoundAContinuationQueryToTheSelectedProfilesProgress() {
    var identity = identities.createIdentity();
    var viewer = identities.profileIdentityOf(identity);
    var profile = identity.profile().getId();
    var otherProfile = identities.createIdentity().profile().getId();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    for (var index = 0; index < 50; index++) {
      var file =
          MediaFile.builder()
              .libraryId(library.getId())
              .status(MediaFileStatus.MATCHED)
              .filename("movie.mkv")
              .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
              .build();
      var movie =
          movies.saveAndFlush(
              Movie.builder()
                  .title("Movie " + index)
                  .titleSort("Movie " + index)
                  .library(library)
                  .files(Set.of(file))
                  .build());
      if (index >= 32) {
        continue;
      }

      progress.saveAndFlush(
          SessionProgress.builder()
              .sessionId(UUID.randomUUID())
              .profileId(profile)
              .mediaFileId(movie.getFiles().iterator().next().getId())
              .positionSeconds(30)
              .percentComplete(1)
              .durationSeconds(3000)
              .build());
    }

    jdbc.update(
        """
        INSERT INTO session_progress
        SELECT (jsonb_populate_record(NULL::session_progress, to_jsonb(seed) ||
          jsonb_build_object('id', gen_random_uuid(), 'session_id', gen_random_uuid(),
            'profile_id', ?::uuid))).*
        FROM (SELECT * FROM session_progress WHERE profile_id = ? LIMIT 1) seed
        CROSS JOIN generate_series(1, 2000)
        """,
        otherProfile,
        profile);
    jdbc.execute("ANALYZE session_progress, media_file, watch_history");
    var first = service.getPage(viewer, firstRows(12));
    var plans =
        AnalyzedSelects.builder()
            .dsl(dsl)
            .jdbc(jdbc)
            .json(mapper)
            .build()
            .of(() -> {
              var next = service.getPage(viewer, rowsAfter(12, first.rows().getLast()));
              assertThat(next.rows()).hasSize(12).doesNotContainAnyElementsOf(first.rows());
              assertThat(next.hasNextPage()).isTrue();
              assertThat(next.hasPreviousPage()).isTrue();
            });

    assertThat(plans).as("the read of the Profile's policy, then of the page").hasSize(2);
    var plan = plans.getLast();
    assertThat(plan.at("/0/Plan/Node Type").asString()).isEqualTo("Limit");
    assertThat(plan.at("/0/Plan/Actual Rows").asLong()).isEqualTo(14);
    assertThat(plan.findParents("Relation Name"))
        .filteredOn(node -> node.path("Relation Name").asString().equals("session_progress"))
        .isNotEmpty()
        .allSatisfy(node -> {
          assertThat(node.path("Actual Rows").asLong()).isLessThanOrEqualTo(32);
          assertThat(node.path("Rows Removed by Filter").asLong()).isLessThanOrEqualTo(32);
        });
  }
}
