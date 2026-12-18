package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SystemActor;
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
  private static final UUID ITEM_LINKED_FIRST =
      UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID ITEM_LINKED_LATER =
      UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID OTHER_LIBRARYS_ITEM =
      UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final UUID ITEM_WITH_THE_HIGHER_LINK_ID =
      UUID.fromString("00000000-0000-0000-0000-000000000004");
  private static final UUID ITEM_WITH_THE_LOWER_LINK_ID =
      UUID.fromString("00000000-0000-0000-0000-000000000005");
  private static final String UNIQUE_VIOLATION = "23505";

  @Autowired private DataSource dataSource;
  @Autowired private DSLContext dsl;
  @Autowired private Flyway flyway;

  private String schema;

  @BeforeEach
  void storeDuplicateTmdbIdsBeforeTheUpgrade() throws SQLException {
    schema = "one_item_per_tmdb_id_" + UUID.randomUUID().toString().replace("-", "");
    dsl.createSchema(schema).execute();
    executeInSchema(
        """
        CREATE TABLE library (id UUID PRIMARY KEY);
        CREATE TABLE base_collectable (id UUID PRIMARY KEY, library_id UUID REFERENCES library);
        CREATE TABLE external_identifier (
          id UUID PRIMARY KEY DEFAULT gen_random_uuid(), created_on TIMESTAMPTZ NOT NULL,
          created_by UUID, last_modified_on TIMESTAMPTZ, last_modified_by UUID,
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

  @AfterEach
  void dropSchema() {
    dsl.dropSchema(schema).cascade().execute();
  }

  @Test
  @DisplayName(
      "Should drop only the newer links to a TMDB id in a library when the schema is upgraded")
  void shouldDropOnlyTheNewerLinksToATmdbIdInALibraryWhenTheSchemaIsUpgraded() throws SQLException {
    upgradeTheSchema();

    assertThat(storedProviderIds())
        .containsExactly(
            tuple(ITEM_LINKED_FIRST, "IMDB", LIBRARY),
            tuple(ITEM_LINKED_FIRST, "TMDB", LIBRARY),
            tuple(ITEM_LINKED_LATER, "IMDB", LIBRARY),
            tuple(OTHER_LIBRARYS_ITEM, "TMDB", OTHER_LIBRARY),
            tuple(null, "TMDB", null));
  }

  @Test
  @DisplayName(
      "Should keep the link with the lower id when two links to one TMDB id were stored at the same"
          + " time")
  void shouldKeepTheLinkWithTheLowerIdWhenTwoLinksToOneTmdbIdWereStoredAtTheSameTime()
      throws SQLException {
    executeInSchema(
        """
        INSERT INTO base_collectable VALUES
          ('00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-00000000000a'),
          ('00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-00000000000a');
        INSERT INTO external_identifier
          (id, created_on, external_source_type, external_id, entity_id) VALUES
          ('00000000-0000-0000-0000-0000000000f2', '2026-05-01', 'TMDB', '550',
           '00000000-0000-0000-0000-000000000004'),
          ('00000000-0000-0000-0000-0000000000f1', '2026-05-01', 'TMDB', '550',
           '00000000-0000-0000-0000-000000000005');
        """);

    upgradeTheSchema();

    assertThat(storedProviderIds())
        .contains(tuple(ITEM_WITH_THE_LOWER_LINK_ID, "TMDB", LIBRARY))
        .doesNotContain(tuple(ITEM_WITH_THE_HIGHER_LINK_ID, "TMDB", LIBRARY));
  }

  @Test
  @DisplayName(
      "Should reject a second item's TMDB id in the same library when the schema is upgraded")
  void shouldRejectASecondItemsTmdbIdInTheSameLibraryWhenTheSchemaIsUpgraded() throws SQLException {
    upgradeTheSchema();

    assertThatThrownBy(
            () ->
                executeInSchema(
                    "INSERT INTO external_identifier (created_on, external_source_type,"
                        + " external_id, entity_id) VALUES (now(), 'TMDB', '27205', '"
                        + ITEM_LINKED_LATER
                        + "')"))
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> assertThat(failure.getSQLState()).isEqualTo(UNIQUE_VIOLATION));
  }

  @Test
  @DisplayName(
      "Should record the item's library when an item takes a provider id that no item held")
  void shouldRecordTheItemsLibraryWhenAnItemTakesAProviderIdThatNoItemHeld() throws SQLException {
    upgradeTheSchema();

    executeInSchema(
        "UPDATE external_identifier SET entity_id = '"
            + ITEM_LINKED_LATER
            + "' WHERE entity_id IS NULL");

    assertThat(storedProviderIds()).contains(tuple(ITEM_LINKED_LATER, "TMDB", LIBRARY));
  }

  // The server's schema fills each provider id row's audit columns by trigger (V079), so every
  // write in the upgrade has to name an actor.
  private void upgradeTheSchema() throws SQLException {
    executeInSchema(
        "CREATE TRIGGER fill_audit_columns BEFORE INSERT OR UPDATE ON external_identifier"
            + " FOR EACH ROW EXECUTE FUNCTION public.fill_audit_columns()");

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

  private List<Tuple> storedProviderIds() throws SQLException {
    try (var connection = schemaConnection();
        var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT entity_id, external_source_type, library_id FROM external_identifier"
                    + " ORDER BY created_on, external_source_type, id")) {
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

  // The triggers read the item's library through the search path, as the server's own schema does,
  // and the audit trigger reads the transaction's actor.
  private void executeInSchema(String sql) throws SQLException {
    try (var connection = schemaConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("SELECT set_config('streamarr.actor_id', '" + SystemActor.ID + "', true)");
      statement.execute(sql);
      connection.commit();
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
