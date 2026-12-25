package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.tables.AccountInvitation.ACCOUNT_INVITATION;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.fixtures.UpgradeDatabase;
import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

@Tag("IntegrationTest")
@DisplayName("Kid Content Ceiling Migration Integration Tests")
class KidContentCeilingMigrationIT extends AbstractIntegrationTest {

  private static final UUID WRITER = UUID.fromString("00000000-0000-0000-0000-0000000000ff");

  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private Flyway flyway;

  private UpgradeDatabase database;
  private DSLContext dsl;

  @BeforeEach
  void storeKidsWithoutContentCeilingBeforeTheUpgrade() throws SQLException {
    database = UpgradeDatabase.create(connectionDetails);
    dsl = DSL.using(database.dataSource(), SQLDialect.POSTGRES);
    migrateTo("144");
    dsl.transaction(transaction -> {
      var statements = transaction.dsl();
      statements.fetch("SELECT set_config('streamarr.actor_id', '" + WRITER + "', true)");
      statements.execute(
          """
          INSERT INTO household (id, name)
          VALUES ('00000000-0000-0000-0000-00000000000a', 'Home');

          INSERT INTO profile (id, household_id, name, kind, maximum_allowed_rating_age) VALUES
            ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-00000000000a',
             'Parent', 'ADULT', NULL),
            ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-00000000000a',
             'Kid without a ceiling', 'KID', NULL),
            ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-00000000000a',
             'Kid with a ceiling', 'KID', 7);

          INSERT INTO user_account
            (id, email, display_name, password_hash, household_id, household_role,
             personal_profile_id)
          VALUES
            ('00000000-0000-0000-0000-00000000000b', 'parent@example.com', 'Parent', 'hash',
             '00000000-0000-0000-0000-00000000000a', 'ADMIN',
             '00000000-0000-0000-0000-000000000001');

          INSERT INTO profile_manager (account_id, profile_id) VALUES
            ('00000000-0000-0000-0000-00000000000b', '00000000-0000-0000-0000-000000000002'),
            ('00000000-0000-0000-0000-00000000000b', '00000000-0000-0000-0000-000000000003');

          INSERT INTO profile_household_share (profile_id, household_id, status, structural) VALUES
            ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-00000000000a',
             'ACTIVE', TRUE),
            ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-00000000000a',
             'ACTIVE', FALSE),
            ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-00000000000a',
             'ACTIVE', FALSE);

          INSERT INTO account_invitation
            (recipient_email, household_id, household_name, household_role, profile_name,
             profile_kind, maximum_allowed_rating_age, status, decided_at, expires_at, public_id,
             secret_digest)
          VALUES
            ('waiting-kid@example.com', '00000000-0000-0000-0000-00000000000a', 'Home', 'MEMBER',
             'Waiting Kid', 'KID', NULL, 'PENDING', NULL, now() + INTERVAL '1 day', 'one',
             decode(repeat('00', 32), 'hex')),
            ('limited-kid@example.com', '00000000-0000-0000-0000-00000000000a', 'Home', 'MEMBER',
             'Limited Kid', 'KID', 7, 'PENDING', NULL, now() + INTERVAL '1 day', 'two',
             decode(repeat('00', 32), 'hex')),
            ('waiting-adult@example.com', '00000000-0000-0000-0000-00000000000a', 'Home', 'MEMBER',
             'Waiting Adult', 'ADULT', NULL, 'PENDING', NULL, now() + INTERVAL '1 day', 'three',
             decode(repeat('00', 32), 'hex')),
            ('canceled-kid@example.com', '00000000-0000-0000-0000-00000000000a', 'Home', 'MEMBER',
             'Canceled Kid', 'KID', NULL, 'CANCELED', now(), now() + INTERVAL '1 day', 'four',
             decode(repeat('00', 32), 'hex'));
          """);
    });
  }

  @AfterEach
  void dropDatabase() throws SQLException {
    database.close();
  }

  @Test
  @DisplayName("Should give only Kid Profiles without a Content Ceiling age 10 when upgrading")
  void shouldGiveOnlyKidProfilesWithoutContentCeilingAge10WhenUpgrading() {
    migrateTo("145");

    assertThat(dsl.fetch(PROFILE).intoMap(PROFILE.NAME, PROFILE.MAXIMUM_ALLOWED_RATING_AGE))
        .containsOnly(
            entry("Parent", null),
            entry("Kid without a ceiling", 10),
            entry("Kid with a ceiling", 7));
  }

  @Test
  @DisplayName("Should give only waiting Kid invitations without a ceiling age 10 when upgrading")
  void shouldGiveOnlyWaitingKidInvitationsWithoutCeilingAge10WhenUpgrading() {
    migrateTo("145");

    assertThat(
            dsl.fetch(ACCOUNT_INVITATION)
                .intoMap(
                    ACCOUNT_INVITATION.PROFILE_NAME, ACCOUNT_INVITATION.MAXIMUM_ALLOWED_RATING_AGE))
        .containsOnly(
            entry("Waiting Kid", 10),
            entry("Limited Kid", 7),
            entry("Waiting Adult", null),
            entry("Canceled Kid", null));
  }

  @Test
  @DisplayName("Should record the System actor only on changed Profiles when upgrading")
  void shouldRecordSystemActorOnlyOnChangedProfilesWhenUpgrading() {
    migrateTo("145");

    assertThat(dsl.fetch(PROFILE).intoMap(PROFILE.NAME, PROFILE.LAST_MODIFIED_BY))
        .containsOnly(
            entry("Parent", WRITER),
            entry("Kid without a ceiling", SystemActor.ID),
            entry("Kid with a ceiling", WRITER));
  }

  private void migrateTo(String version) {
    Flyway.configure()
        .configuration(flyway.getConfiguration())
        .dataSource(database.dataSource())
        .target(version)
        .load()
        .migrate();
  }
}
