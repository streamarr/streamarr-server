package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SystemActor;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Added Time Migration Tests")
class AddedTimeMigrationIT extends AbstractIntegrationTest {
  @Autowired private DataSource dataSource;
  @Autowired private Flyway flyway;
  @Autowired private DSLContext dsl;

  private final String schema = "added_" + UUID.randomUUID().toString().replace("-", "");

  @Test
  @DisplayName("Should date existing libraries from stored arrivals when upgrading")
  void shouldDateExistingLibrariesFromStoredArrivalsWhenUpgrading() throws SQLException {
    try (var db = connection();
        var sql = db.createStatement()) {
      try (var libraries = sql.executeQuery("SELECT first_scan_period FROM library")) {
        assertThat(libraries.next()).isTrue();
        assertThat(libraries.getString(1)).isEqualTo("CLOSED");
      }

      try (var items =
          sql.executeQuery(
              "SELECT title_sort, added_at, last_modified_by, created_on FROM base_collectable WHERE added_at IS NOT NULL")) {
        var dates = new HashMap<String, Instant>();
        while (items.next()) {
          var title = items.getString("title_sort");
          var added = items.getObject("added_at", OffsetDateTime.class).toInstant();
          dates.put(title, added);
          assertThat(items.getObject("last_modified_by", UUID.class))
              .as(title)
              .isEqualTo(SystemActor.ID);
          if (!Set.of("Series", "Season", "Later season").contains(title)) {
            assertThat(added)
                .as(title)
                .isEqualTo(items.getObject("created_on", OffsetDateTime.class).toInstant());
          }
        }

        assertThat(dates)
            .hasSize(10)
            .containsEntry("Movie", Instant.parse("2018-01-01T00:00:00Z"))
            .containsEntry("Playable movie", Instant.parse("2017-01-01T00:00:00Z"))
            .containsEntry("Older", Instant.parse("2021-01-01T00:00:00Z"))
            .containsEntry("Latest playable", Instant.parse("2022-01-01T00:00:00Z"))
            .containsEntry("Fileless episode", Instant.parse("2023-01-01T00:00:00Z"))
            .containsEntry("Unplayable", Instant.parse("2025-01-01T00:00:00Z"))
            .containsEntry("Season", Instant.parse("2022-01-01T00:00:00Z"))
            .containsEntry("Newest", Instant.parse("2024-01-01T00:00:00Z"))
            .containsEntry("Later season", Instant.parse("2024-01-01T00:00:00Z"))
            .containsEntry("Series", Instant.parse("2024-01-01T00:00:00Z"));
      }
    }
  }

  @Test
  @DisplayName("Should leave a series and its season undated when no episode is playable")
  void shouldLeaveASeriesAndItsSeasonUndatedWhenNoEpisodeIsPlayable() throws SQLException {
    try (var db = connection();
        var sql = db.createStatement();
        var items =
            sql.executeQuery("SELECT title_sort FROM base_collectable WHERE added_at IS NULL")) {
      var undated = new HashSet<String>();
      while (items.next()) {
        undated.add(items.getString("title_sort"));
      }

      assertThat(undated).containsExactlyInAnyOrder("Empty series", "Empty season");
    }
  }

  @Test
  @DisplayName("Should start the first-scan period when a library is added after upgrading")
  void shouldStartTheFirstScanPeriodWhenALibraryIsAddedAfterUpgrading() throws SQLException {
    try (var db = connection();
        var sql = db.createStatement();
        var added =
            sql.executeQuery("INSERT INTO library DEFAULT VALUES RETURNING first_scan_period")) {
      assertThat(added.next()).isTrue();
      assertThat(added.getString(1)).isEqualTo("OPEN");
    }
  }

  @Test
  @DisplayName("Should expire unknown file loss times when existing items are fileless")
  void shouldExpireUnknownFileLossTimesWhenExistingItemsAreFileless() throws SQLException {
    try (var db = connection();
        var sql = db.createStatement();
        var items =
            sql.executeQuery(
                "SELECT title_sort, lost_files_at < now() - interval '24 hours' AS expired FROM base_collectable WHERE lost_files_at IS NOT NULL")) {
      var fileless = new HashSet<String>();
      while (items.next()) {
        var title = items.getString("title_sort");
        assertThat(items.getBoolean("expired")).as(title).isTrue();
        fileless.add(title);
      }

      assertThat(fileless).containsExactlyInAnyOrder("Movie", "Fileless episode", "Unplayable");
    }
  }

  @BeforeEach
  void upgradeLibrary() throws SQLException {
    dsl.createSchema(schema).execute();
    try (var db = connection();
        var sql = db.createStatement()) {
      sql.execute(
          """
          CREATE TABLE library (id UUID PRIMARY KEY DEFAULT gen_random_uuid());
          CREATE TABLE base_collectable (id INT PRIMARY KEY, created_on TIMESTAMPTZ, title_sort TEXT, library_id UUID, created_by UUID, last_modified_by UUID, last_modified_on TIMESTAMPTZ);
          CREATE TABLE movie (id INT PRIMARY KEY);
          CREATE TABLE series (id INT PRIMARY KEY);
          CREATE TABLE season (id INT PRIMARY KEY, series_id INT);
          CREATE TABLE episode (id INT PRIMARY KEY, season_id INT);
          CREATE TABLE media_file (media_id INT);
          INSERT INTO library DEFAULT VALUES;
          INSERT INTO base_collectable (id, created_on, title_sort) VALUES
            (1,'2018-01-01 00:00:00+00','Movie'),(2,'2019-01-01 00:00:00+00','Series'),
            (3,'2020-01-01 00:00:00+00','Season'),(4,'2021-01-01 00:00:00+00','Older'),
            (5,'2022-01-01 00:00:00+00','Latest playable'),(6,'2023-01-01 00:00:00+00','Fileless episode'),
            (7,'2017-01-01 00:00:00+00','Playable movie'),(8,'2020-01-01 00:00:00+00','Later season'),
            (9,'2024-01-01 00:00:00+00','Newest'),(10,'2020-01-01 00:00:00+00','Empty series'),
            (11,'2020-01-01 00:00:00+00','Empty season'),(12,'2025-01-01 00:00:00+00','Unplayable');
          CREATE INDEX idx_base_collectable_library_created_id ON base_collectable (library_id, created_on, id);
          CREATE TRIGGER fill_audit_columns BEFORE UPDATE ON base_collectable
              FOR EACH ROW EXECUTE FUNCTION public.fill_audit_columns();
          INSERT INTO movie VALUES (1),(7);
          INSERT INTO series VALUES (2),(10);
          INSERT INTO season VALUES (3,2),(8,2),(11,10);
          INSERT INTO episode VALUES (4,3),(5,3),(6,3),(9,8),(12,11);
          INSERT INTO media_file VALUES (4),(5),(7),(9);
          """);
      db.commit();
    }

    Flyway.configure()
        .configuration(flyway.getConfiguration())
        .schemas(schema)
        .defaultSchema(schema)
        .baselineVersion("143")
        .baselineOnMigrate(true)
        .target("144")
        .load()
        .migrate();
  }

  @AfterEach
  void removeLibrarySchema() {
    dsl.dropSchema(schema).cascade().execute();
  }

  private Connection connection() throws SQLException {
    var db = dataSource.getConnection();
    try {
      db.setAutoCommit(false);
      try (var path = db.prepareStatement("SELECT set_config('search_path', ?, true)")) {
        path.setString(1, schema + ", public");
        path.execute();
      }

      return db;
    } catch (SQLException failure) {
      db.close();
      throw failure;
    }
  }

  @Test
  @DisplayName("Should replace the audit order index when upgrading the Added sort")
  void shouldReplaceTheAuditOrderIndexWhenUpgradingTheAddedSort() throws SQLException {
    try (var db = connection();
        var sql = db.createStatement();
        var indexes =
            sql.executeQuery(
                """
                SELECT pg_get_indexdef(indexrelid, 2, true)
                FROM pg_index
                WHERE indrelid = 'base_collectable'::regclass
                  AND pg_get_indexdef(indexrelid, 1, true) = 'library_id'
                """)) {
      var orderColumns = new HashSet<String>();
      while (indexes.next()) {
        orderColumns.add(indexes.getString(1));
      }

      assertThat(orderColumns)
          .hasSize(2)
          .allSatisfy(
              column -> assertThat(column).contains("added_at").doesNotContain("created_on"));
    }
  }
}
