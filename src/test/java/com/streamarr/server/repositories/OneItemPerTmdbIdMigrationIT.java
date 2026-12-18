package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.AbstractIntegrationTest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.assertj.core.groups.Tuple;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("One Item Per TMDB Id Migration Integration Tests")
class OneItemPerTmdbIdMigrationIT extends AbstractIntegrationTest {

  private static final UUID LIBRARY = UUID.fromString("00000000-0000-0000-0000-00000000000a");
  private static final UUID OTHER_LIBRARY = UUID.fromString("00000000-0000-0000-0000-00000000000b");
  private static final UUID OLDER_ITEM = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID NEWER_ITEM = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID OTHER_LIBRARYS_ITEM =
      UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final String UNIQUE_VIOLATION = "23505";

  @Autowired private DataSource dataSource;
  @Autowired private DSLContext dsl;
  @Autowired private Flyway flyway;

  private String schema;

  @BeforeEach
  void upgradeSchemaHoldingDuplicateTmdbIds() throws SQLException {
    schema = "one_item_per_tmdb_id_" + UUID.randomUUID().toString().replace("-", "");
    dsl.createSchema(schema).execute();
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      statement.execute("SET search_path = " + schema + ", public");
      statement.execute(
          """
          CREATE TABLE library (id UUID PRIMARY KEY);
          CREATE TABLE base_collectable (id UUID PRIMARY KEY, library_id UUID REFERENCES library);
          CREATE TABLE external_identifier (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(), created_on TIMESTAMPTZ NOT NULL,
            external_source_type TEXT NOT NULL, external_id TEXT NOT NULL,
            entity_id UUID REFERENCES base_collectable ON DELETE CASCADE);
          INSERT INTO library VALUES
            ('00000000-0000-0000-0000-00000000000a'), ('00000000-0000-0000-0000-00000000000b');
          INSERT INTO base_collectable VALUES
            ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-00000000000a'),
            ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-00000000000a'),
            ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-00000000000b');
          INSERT INTO external_identifier
            (created_on, external_source_type, external_id, entity_id) VALUES
            ('2026-01-01', 'TMDB', '27205', '00000000-0000-0000-0000-000000000001'),
            ('2026-01-01', 'IMDB', 'tt1375666', '00000000-0000-0000-0000-000000000001'),
            ('2026-02-01', 'TMDB', '27205', '00000000-0000-0000-0000-000000000002'),
            ('2026-02-01', 'IMDB', 'tt1375666', '00000000-0000-0000-0000-000000000002'),
            ('2026-03-01', 'TMDB', '27205', '00000000-0000-0000-0000-000000000003'),
            ('2026-04-01', 'TMDB', '603', NULL);
          """);
    }

    Flyway.configure()
        .configuration(flyway.getConfiguration())
        .schemas(schema)
        .defaultSchema(schema)
        .baselineVersion("140")
        .baselineOnMigrate(true)
        .target("141")
        .load()
        .migrate();
  }

  @AfterEach
  void dropSchema() {
    dsl.dropSchema(schema).cascade().execute();
  }

  @Test
  @DisplayName(
      "Should keep the oldest item's TMDB id and a newer duplicate's other provider ids when the"
          + " schema is upgraded")
  void shouldKeepTheOldestItemsTmdbIdAndANewerDuplicatesOtherProviderIdsWhenTheSchemaIsUpgraded()
      throws SQLException {
    assertThat(storedProviderIds())
        .containsExactly(
            tuple(OLDER_ITEM, "IMDB", LIBRARY),
            tuple(OLDER_ITEM, "TMDB", LIBRARY),
            tuple(NEWER_ITEM, "IMDB", LIBRARY),
            tuple(OTHER_LIBRARYS_ITEM, "TMDB", OTHER_LIBRARY),
            tuple(null, "TMDB", null));
  }

  @Test
  @DisplayName(
      "Should reject a second item's TMDB id in the same library when the schema is upgraded")
  void shouldRejectASecondItemsTmdbIdInTheSameLibraryWhenTheSchemaIsUpgraded() {
    assertThatThrownBy(
            () ->
                executeInSchema(
                    "INSERT INTO external_identifier (created_on, external_source_type,"
                        + " external_id, entity_id) VALUES (now(), 'TMDB', '27205', '"
                        + NEWER_ITEM
                        + "')"))
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> assertThat(failure.getSQLState()).isEqualTo(UNIQUE_VIOLATION));
  }

  @Test
  @DisplayName(
      "Should record the item's library when an item takes a provider id that no item held")
  void shouldRecordTheItemsLibraryWhenAnItemTakesAProviderIdThatNoItemHeld() throws SQLException {
    executeInSchema(
        "UPDATE external_identifier SET entity_id = '"
            + OTHER_LIBRARYS_ITEM
            + "' WHERE entity_id IS NULL");

    assertThat(storedProviderIds()).contains(tuple(OTHER_LIBRARYS_ITEM, "TMDB", OTHER_LIBRARY));
  }

  private List<Tuple> storedProviderIds() throws SQLException {
    try (var connection = schemaConnection();
        var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT entity_id, external_source_type, library_id FROM external_identifier"
                    + " ORDER BY created_on, external_source_type")) {
      var providerIds = new ArrayList<Tuple>();
      while (rows.next()) {
        providerIds.add(
            tuple(
                rows.getObject("entity_id", UUID.class),
                rows.getString("external_source_type"),
                rows.getObject("library_id", UUID.class)));
      }

      return providerIds;
    }
  }

  // The trigger reads the item's library through the search path, as the server's own schema does.
  private void executeInSchema(String sql) throws SQLException {
    try (var connection = schemaConnection();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private Connection schemaConnection() throws SQLException {
    var connection = dataSource.getConnection();
    try (var statement = connection.createStatement()) {
      statement.execute("SET search_path = " + schema + ", public");
    } catch (SQLException failure) {
      connection.close();
      throw failure;
    }

    return connection;
  }
}
