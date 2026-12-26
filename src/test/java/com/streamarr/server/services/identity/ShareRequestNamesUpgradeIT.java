package com.streamarr.server.services.identity;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.UpgradeDatabaseConfiguration;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Starts the server on share requests that an earlier version stored under the names "offer" and
 * "reject". Each test has its own people, so none reads what another one changes.
 */
@Tag("IntegrationTest")
@DisplayName("Share Request Names Upgrade Integration Tests")
@Import(ShareRequestNamesUpgradeIT.UpgradeConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ShareRequestNamesUpgradeIT extends AbstractIntegrationTest {

  private static final String LAST_VERSION_WITH_THE_OLD_NAMES = "153";

  private static final Person THEO = Person.named("Theo");
  private static final Person ROSA = Person.named("Rosa");
  private static final UUID CASEY_ID = UUID.randomUUID();
  private static final UUID DECLINED_SHARE_ID = UUID.randomUUID();
  private static final UUID SHARE_OF_UNAUTHORIZED_REQUESTER_ID = UUID.randomUUID();
  private static final UUID SHARE_OF_FORMER_MANAGER_ID = UUID.randomUUID();
  private static final UUID SHARE_OF_DELETED_ACCOUNT_ID = UUID.randomUUID();

  private static final Person NINA = Person.named("Nina");
  private static final Person CLEO = Person.named("Cleo");
  private static final UUID KAI_ID = UUID.randomUUID();
  private static final UUID WAITING_SHARE_ID = UUID.randomUUID();

  private static final Person IVAN = Person.named("Ivan");
  private static final Person DANA = Person.named("Dana");
  private static final UUID NORA_ID = UUID.randomUUID();
  private static final UUID ACTIVE_SHARE_ID = UUID.randomUUID();

  private static final String NOTIFICATIONS =
      """
      query {
        notifications(first: 10) {
          edges {
            node {
              message
              ... on ProfileShareRequestedNotification { requestAnswer: answer }
              ... on ProfileShareAnsweredNotification { answer }
              ... on ProfileShareEndedNotification { endedBy }
            }
          }
        }
      }
      """;

  @Autowired private MockMvc mockMvc;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private HouseholdRepository householdRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private JdbcTemplate jdbc;

  @Test
  @DisplayName("Should list the Household's Notifications when they were stored before the upgrade")
  void shouldListHouseholdsNotificationsWhenTheyWereStoredBeforeUpgrade() throws Exception {
    query(ROSA, NOTIFICATIONS)
        .andExpect(
            jsonPath(
                "$.data.notifications.edges[*].node.message",
                containsInAnyOrder(
                    "The request to share the Profile “Casey” with your Household was declined.",
                    "The Profile “Casey” is no longer shared with your Household.")))
        .andExpect(
            jsonPath("$.data.notifications.edges[*].node.requestAnswer")
                .value(containsInAnyOrder("DECLINED")))
        .andExpect(
            jsonPath("$.data.notifications.edges[*].node.endedBy")
                .value(containsInAnyOrder("PROFILE_SIDE")));
  }

  @Test
  @DisplayName(
      "Should list a ProfileManager's Notifications when they were stored before the upgrade")
  void shouldListProfileManagersNotificationsWhenTheyWereStoredBeforeUpgrade() throws Exception {
    query(THEO, NOTIFICATIONS)
        .andExpect(
            jsonPath(
                "$.data.notifications.edges[*].node.message",
                containsInAnyOrder(
                    "The request to share the Profile “Casey” with “Rosa's” was declined.",
                    "The invitation to manage “Casey” was declined.",
                    "Your invitation to manage “Casey” was declined.",
                    "You no longer manage “Casey”.")))
        .andExpect(
            jsonPath("$.data.notifications.edges[*].node.answer")
                .value(containsInAnyOrder("DECLINED")));
  }

  @Test
  @DisplayName(
      "Should give each share request its status and reason in today's words when it ended before"
          + " the upgrade")
  void shouldGiveEachShareRequestItsStatusAndReasonInTodaysWordsWhenItEndedBeforeUpgrade()
      throws Exception {
    query(
            THEO,
            """
            query { profileShares(profileId: "%s") {
              edges { node { id status invalidationReason } } } }
            """
                .formatted(CASEY_ID))
        .andExpect(
            jsonPath(
                "$.data.profileShares.edges[*].node",
                containsInAnyOrder(
                    share(DECLINED_SHARE_ID, "DECLINED", null),
                    share(
                        SHARE_OF_UNAUTHORIZED_REQUESTER_ID,
                        "INVALIDATED",
                        "requester can no longer share this Profile"),
                    share(
                        SHARE_OF_FORMER_MANAGER_ID,
                        "INVALIDATED",
                        "requester no longer manages this Profile"),
                    share(
                        SHARE_OF_DELETED_ACCOUNT_ID,
                        "INVALIDATED",
                        "requester's Account was deleted"))));
  }

  @Test
  @DisplayName("Should let a HouseholdAdmin accept a share request when it waited for the upgrade")
  void shouldLetHouseholdAdminAcceptShareRequestWhenItWaitedForUpgrade() throws Exception {
    query(CLEO, NOTIFICATIONS)
        .andExpect(
            jsonPath("$.data.notifications.edges[0].node.message")
                .value("Review the request to share the Profile “Kai” with your Household."));
    query(
            CLEO,
            """
            query { householdShares(householdId: "%s", statuses: [PENDING]) {
              edges { node { id status } } } }
            """
                .formatted(CLEO.householdId()))
        .andExpect(
            jsonPath("$.data.householdShares.edges[*].node.id")
                .value(containsInAnyOrder(WAITING_SHARE_ID.toString())));

    query(
            CLEO,
            """
            mutation { acceptProfileShare(input: {shareId: "%s"}) {
              share { status } userErrors { __typename } } }
            """
                .formatted(WAITING_SHARE_ID))
        .andExpect(jsonPath("$.data.acceptProfileShare.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.acceptProfileShare.share.status").value("ACTIVE"));
  }

  @Test
  @DisplayName(
      "Should no longer ask a Household again when a share from before the upgrade ends there")
  void shouldNoLongerAskHouseholdAgainWhenShareFromBeforeUpgradeEndsThere() throws Exception {
    assertThat(householdsToRequestAgain()).containsExactly(DANA.householdId());

    query(
            DANA,
            """
            mutation { endProfileShare(input: {shareId: "%s"}) {
              share { status } userErrors { __typename } } }
            """
                .formatted(ACTIVE_SHARE_ID))
        .andExpect(jsonPath("$.data.endProfileShare.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.endProfileShare.share.status").value("ENDED"));

    assertThat(householdsToRequestAgain()).isEmpty();
  }

  // PostgreSQL names a column's NOT NULL constraint itself and keeps that name when the table gets
  // another one. No error shows it, so those stay.
  @Test
  @DisplayName("Should name nothing in the database after an offer when the upgrade has run")
  void shouldNameNothingInDatabaseAfterAnOfferWhenUpgradeHasRun() {
    assertThat(
            jdbc.queryForList(
                """
                SELECT 'function ' || proname FROM pg_proc
                WHERE pronamespace = 'public'::regnamespace
                  AND (proname ILIKE '%offer%' OR prosrc ILIKE '%offer%')
                UNION ALL
                SELECT 'trigger ' || tgname FROM pg_trigger WHERE tgname ILIKE '%offer%'
                UNION ALL
                SELECT 'relation ' || relname FROM pg_class WHERE relname ILIKE '%offer%'
                UNION ALL
                SELECT 'column ' || attname FROM pg_attribute WHERE attname ILIKE '%offer%'
                UNION ALL
                SELECT 'constraint ' || conname FROM pg_constraint
                WHERE contype <> 'n' AND conname ILIKE '%offer%'
                """,
                String.class))
        .isEmpty();
  }

  private ResultActions query(Person reader, String document) throws Exception {
    return mockMvc
        .perform(graphqlRequest(authTestSupport.accountBearer(signedIn(reader)), document))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist());
  }

  private static Map<String, String> share(UUID id, String status, String invalidationReason) {
    var share = new HashMap<String, String>();
    share.put("id", id.toString());
    share.put("status", status);
    share.put("invalidationReason", invalidationReason);
    return share;
  }

  private TestIdentity signedIn(Person person) {
    return authTestSupport.signInAgain(
        TestIdentity.builder()
            .account(userAccountRepository.findById(person.accountId()).orElseThrow())
            .household(householdRepository.findById(person.householdId()).orElseThrow())
            .profile(profileRepository.findById(person.profileId()).orElseThrow())
            .build());
  }

  private List<UUID> householdsToRequestAgain() {
    return jdbc.queryForList(
        "SELECT household_id FROM account_invitation_share_household", UUID.class);
  }

  /** The HouseholdAdmin of their own Household, which is named after them. */
  private record Person(UUID accountId, UUID householdId, UUID profileId, String name) {

    static Person named(String name) {
      return new Person(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), name);
    }

    String householdName() {
      return name + "'s";
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  @Import(UpgradeDatabaseConfiguration.class)
  static class UpgradeConfiguration {

    @Bean
    FlywayMigrationStrategy storeSharingUnderTheOldNames() {
      return flyway -> {
        Flyway.configure()
            .configuration(flyway.getConfiguration())
            .target(LAST_VERSION_WITH_THE_OLD_NAMES)
            .load()
            .migrate();
        store(flyway.getConfiguration().getDataSource());
        flyway.migrate();
      };
    }
  }

  private static void store(DataSource dataSource) {
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute(
          "SELECT set_config('streamarr.actor_id', '%s', true)".formatted(SystemActor.ID));
      storeAnswersAndEnds(statement);
      storeWaitingShareRequest(statement);
      storeActiveShare(statement);
      connection.commit();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void storeAnswersAndEnds(Statement statement) throws SQLException {
    storePerson(statement, THEO);
    storePerson(statement, ROSA);
    storeManagedProfile(statement, CASEY_ID, "Casey", THEO);
    statement.execute(
        """
        INSERT INTO profile_household_share
          (id, profile_id, household_id, offered_by_account_id, status, invalidation_reason,
           decided_at)
        VALUES
          ('%4$s', '%1$s', '%2$s', '%3$s', 'REJECTED', NULL, NOW()),
          ('%5$s', '%1$s', '%2$s', '%3$s', 'INVALIDATED', 'offerer no longer authorized', NOW()),
          ('%6$s', '%1$s', '%2$s', '%3$s', 'INVALIDATED', 'offering manager lost management',
           NOW()),
          ('%7$s', '%1$s', '%2$s', NULL, 'INVALIDATED', 'offering manager deleted', NOW())
        """
            .formatted(
                CASEY_ID,
                ROSA.householdId(),
                THEO.accountId(),
                DECLINED_SHARE_ID,
                SHARE_OF_UNAUTHORIZED_REQUESTER_ID,
                SHARE_OF_FORMER_MANAGER_ID,
                SHARE_OF_DELETED_ACCOUNT_ID));
    statement.execute(
        """
        INSERT INTO notification
          (recipient_type, recipient_id, kind, form, subject_type, subject_id, snapshot,
           first_event_at, latest_event_at, resolution, resolved_at)
        VALUES
          ('ACCOUNT', '%1$s', 'PROFILE_SHARE_OFFERED', 'REQUEST', 'PROFILE_SHARE',
           gen_random_uuid(), '{"profileName": "Casey", "answer": "REJECTED"}',
           NOW(), NOW(), 'DECIDED', NOW()),
          ('ACCOUNT', '%1$s', 'PROFILE_SHARE_ENDED', 'NEWS', 'PROFILE_SHARE',
           gen_random_uuid(),
           '{"profileName": "Casey", "householdName": "Rosa''s", "reader": "HOUSEHOLD_ADMIN",
             "endedBy": "OFFERING_SIDE"}',
           NOW(), NOW(), NULL, NULL),
          ('ACCOUNT', '%2$s', 'PROFILE_SHARE_ANSWERED', 'NEWS', 'PROFILE_SHARE',
           gen_random_uuid(),
           '{"profileName": "Casey", "householdName": "Rosa''s", "reader": "PROFILE_MANAGER",
             "answer": "REJECTED"}',
           NOW(), NOW(), NULL, NULL),
          ('ACCOUNT', '%2$s', 'PROFILE_MANAGER_INVITATION_RECEIVED', 'REQUEST',
           'PROFILE_MANAGER_INVITATION', gen_random_uuid(),
           '{"profileName": "Casey", "answer": "DECLINED"}', NOW(), NOW(), 'DECIDED', NOW()),
          ('ACCOUNT', '%2$s', 'PROFILE_MANAGER_INVITATION_ANSWERED', 'NEWS',
           'PROFILE_MANAGER_INVITATION', gen_random_uuid(),
           '{"profileName": "Casey", "answer": "DECLINED"}', NOW(), NOW(), NULL, NULL),
          ('ACCOUNT', '%2$s', 'PROFILE_MANAGEMENT_REMOVED', 'NEWS', 'PROFILE',
           gen_random_uuid(), '{"profileName": "Casey"}', NOW(), NOW(), NULL, NULL)
        """
            .formatted(ROSA.accountId(), THEO.accountId()));
  }

  private static void storeWaitingShareRequest(Statement statement) throws SQLException {
    storePerson(statement, NINA);
    storePerson(statement, CLEO);
    storeManagedProfile(statement, KAI_ID, "Kai", NINA);
    statement.execute(
        """
        INSERT INTO profile_household_share
          (id, profile_id, household_id, offered_by_account_id, status, expires_at)
        VALUES ('%s', '%s', '%s', '%s', 'PENDING', NOW() + INTERVAL '1 day')
        """
            .formatted(WAITING_SHARE_ID, KAI_ID, CLEO.householdId(), NINA.accountId()));
    statement.execute(
        """
        INSERT INTO notification
          (recipient_type, recipient_id, kind, form, subject_type, subject_id, snapshot,
           first_event_at, latest_event_at, expires_at)
        VALUES
          ('ACCOUNT', '%s', 'PROFILE_SHARE_OFFERED', 'REQUEST', 'PROFILE_SHARE', '%s',
           '{"profileName": "Kai", "answer": null}', NOW(), NOW(), NOW() + INTERVAL '1 day')
        """
            .formatted(CLEO.accountId(), WAITING_SHARE_ID));
  }

  private static void storeActiveShare(Statement statement) throws SQLException {
    storePerson(statement, IVAN);
    storePerson(statement, DANA);
    storeManagedProfile(statement, NORA_ID, "Nora", IVAN);
    var invitationId = UUID.randomUUID();
    statement.execute(
        """
        INSERT INTO profile_household_share
          (id, profile_id, household_id, offered_by_account_id, status, decided_at)
        VALUES ('%s', '%s', '%s', '%s', 'ACTIVE', NOW())
        """
            .formatted(ACTIVE_SHARE_ID, NORA_ID, DANA.householdId(), IVAN.accountId()));
    statement.execute(
        """
        INSERT INTO account_invitation
          (id, mode, profile_id, recipient_email, household_id, household_name, household_role,
           profile_name, profile_kind, issuer_account_id, expires_at, public_id, secret_digest)
        VALUES
          ('%1$s', 'LINK', '%2$s', 'nora@example.com', '%3$s', 'Ivan''s', 'MEMBER',
           'Nora', 'ADULT', '%4$s', NOW() + INTERVAL '1 day', '%1$s', sha256('code'))
        """
            .formatted(invitationId, NORA_ID, IVAN.householdId(), IVAN.accountId()));
    statement.execute(
        """
        INSERT INTO account_invitation_reoffer (invitation_id, household_id, household_name)
        VALUES ('%s', '%s', 'Dana''s')
        """
            .formatted(invitationId, DANA.householdId()));
  }

  private static void storePerson(Statement statement, Person person) throws SQLException {
    statement.execute(
        "INSERT INTO household (id, name) VALUES ('%s', '%s')"
            .formatted(person.householdId(), person.householdName().replace("'", "''")));
    statement.execute(
        "INSERT INTO profile (id, household_id, name) VALUES ('%s', '%s', '%s')"
            .formatted(person.profileId(), person.householdId(), person.name()));
    statement.execute(
        """
        INSERT INTO user_account
          (id, email, display_name, password_hash, household_id, household_role,
           personal_profile_id)
        VALUES ('%s', '%s@example.com', '%s', 'unused', '%s', 'ADMIN', '%s')
        """
            .formatted(
                person.accountId(),
                person.name(),
                person.name(),
                person.householdId(),
                person.profileId()));
    statement.execute(
        """
        INSERT INTO profile_household_share
          (profile_id, household_id, status, structural, decided_at)
        VALUES ('%s', '%s', 'ACTIVE', TRUE, NOW())
        """
            .formatted(person.profileId(), person.householdId()));
  }

  private static void storeManagedProfile(
      Statement statement, UUID profileId, String name, Person manager) throws SQLException {
    statement.execute(
        "INSERT INTO profile (id, household_id, name) VALUES ('%s', '%s', '%s')"
            .formatted(profileId, manager.householdId(), name));
    statement.execute(
        "INSERT INTO profile_manager (account_id, profile_id) VALUES ('%s', '%s')"
            .formatted(manager.accountId(), profileId));
  }
}
