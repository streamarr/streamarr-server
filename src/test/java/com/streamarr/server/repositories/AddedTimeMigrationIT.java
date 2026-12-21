package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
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

  @Test
  @DisplayName("Should date existing libraries from stored arrivals when upgrading")
  void shouldDateExistingLibrariesFromStoredArrivalsWhenUpgrading() throws SQLException {
    afterMigration(
        "SELECT string_agg(extract(year from added_at)::text, ',' ORDER BY id) FROM base_collectable WHERE (SELECT first_scan_complete FROM library)",
        "2018,2022,2022,2021,2022,2023");
  }

  @Test
  @DisplayName("Should expire unknown departures when existing items are fileless")
  void shouldExpireUnknownDeparturesWhenExistingItemsAreFileless() throws SQLException {
    afterMigration(
        "SELECT string_agg(id::text, ',' ORDER BY id) FROM base_collectable WHERE left_at = '-infinity'",
        "1,6");
  }

  private void afterMigration(String query, String expected) throws SQLException {
    var schema = "added_" + UUID.randomUUID().toString().replace("-", "");
    dsl.createSchema(schema).execute();
    try (var connection = dataSource.getConnection();
        var sql = connection.createStatement()) {
      sql.execute("SET search_path = " + schema + ", public");
      sql.execute(
          """
          CREATE TABLE library (id UUID PRIMARY KEY DEFAULT gen_random_uuid());
          CREATE TABLE base_collectable (id INT PRIMARY KEY, created_on TIMESTAMPTZ, title_sort TEXT, library_id UUID);
          CREATE TABLE movie (id INT PRIMARY KEY);
          CREATE TABLE series (id INT PRIMARY KEY);
          CREATE TABLE season (id INT PRIMARY KEY, series_id INT);
          CREATE TABLE episode (id INT PRIMARY KEY, season_id INT);
          CREATE TABLE media_file (media_id INT);
          INSERT INTO library DEFAULT VALUES;
          INSERT INTO base_collectable (id, created_on) VALUES
            (1,'2018-01-01'),(2,'2019-01-01'),(3,'2020-01-01'),
            (4,'2021-01-01'),(5,'2022-01-01'),(6,'2023-01-01');
          INSERT INTO movie VALUES (1);
          INSERT INTO series VALUES (2);
          INSERT INTO season VALUES (3,2);
          INSERT INTO episode VALUES (4,3),(5,3),(6,3);
          INSERT INTO media_file VALUES (4),(5);
          """);
      Flyway.configure()
          .configuration(flyway.getConfiguration())
          .schemas(schema)
          .defaultSchema(schema)
          .baselineVersion("143")
          .baselineOnMigrate(true)
          .target("144")
          .load()
          .migrate();

      try (var rows = sql.executeQuery(query)) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo(expected);
      }

      sql.execute("RESET search_path");
    } finally {
      dsl.dropSchema(schema).cascade().execute();
    }
  }
}
