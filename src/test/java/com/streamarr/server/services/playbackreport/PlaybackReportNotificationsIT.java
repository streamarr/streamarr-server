package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.notification.NotificationRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.identity.AccountLifecycleService;
import com.streamarr.server.services.identity.ProfileAdministrationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.TestFixtureWork;
import com.streamarr.server.support.WriterRace;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** What becomes of the Notifications about a playback report when it is shared and deleted. */
@Tag("IntegrationTest")
@DisplayName("Playback Report Notifications Integration Tests")
class PlaybackReportNotificationsIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final Duration OLDER_THAN_KEPT = Duration.ofDays(31);

  @Autowired private PlaybackReportNotifications notifications;
  @Autowired private PlaybackReportRetentionSweeper sweeper;
  @Autowired private PlaybackReportRepository reports;
  @Autowired private NotificationRepository notificationRepository;
  @Autowired private UserAccountRepository accounts;
  @Autowired private ProfileRepository profiles;
  @Autowired private ProfileAdministrationService profileAdministration;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileCastSupport cast;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private DSLContext dsl;
  @Autowired private ApplicationEventPublisher events;

  private final List<TestIdentity> identities = new ArrayList<>();
  private TestIdentity viewer;
  private TestIdentity admin;
  private TestIdentity otherAdmin;
  private StoredNotificationRows rows;

  @BeforeEach
  void createViewerAndServerAdmins() {
    rows = new StoredNotificationRows(dsl);
    viewer = track(auth.createIdentity());
    admin = track(serverAdminBeside(viewer));
    otherAdmin = track(serverAdminBeside(viewer));
  }

  @AfterEach
  void deleteIdentities() {
    rows.deleteOf(identities.stream().map(PlaybackReportNotificationsIT::accountOf).toList());
    identities.reversed().forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should dismiss every Notification about a report, read or unread, when the server deletes it"
          + " after 30 days")
  void shouldDismissEveryNotificationAboutAReportWhenTheServerDeletesItAfterThirtyDays() {
    var expired = share(viewer.profile(), OLDER_THAN_KEPT);
    var kept = share(viewer.profile(), Duration.ofDays(29));
    markRead(admin, expired);

    sweeper.sweep();

    assertThat(reports.findById(expired)).isEmpty();
    assertThat(newsAbout(expired)).isEmpty();
    assertThat(recipientsOf(kept)).contains(accountOf(admin), accountOf(otherAdmin));
  }

  @Test
  @DisplayName("Should dismiss the Notifications about a Profile's reports when it is deleted")
  void shouldDismissTheNotificationsAboutAProfilesReportsWhenItIsDeleted() {
    var leaving = leavingProfile();
    var deleted = List.of(share(leaving, Duration.ZERO), share(leaving, Duration.ZERO));
    var kept = share(viewer.profile(), Duration.ZERO);

    assertThat(delete(leaving)).isInstanceOf(Outcome.Accepted.class);

    assertThat(deleted).allSatisfy(report -> assertThat(newsAbout(report)).isEmpty());
    assertThat(recipientsOf(kept)).contains(accountOf(admin), accountOf(otherAdmin));
  }

  @Test
  @DisplayName(
      "Should keep a report for the next hour when another transaction holds one of its"
          + " Notifications")
  void shouldKeepAReportForTheNextHourWhenAnotherTransactionHoldsOneOfItsNotifications()
      throws Exception {
    var report = share(viewer.profile(), OLDER_THAN_KEPT);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var held = lockRow(row("notification", lastNewsAbout(report)))) {
      assertThat(executor.submit(sweeper::sweep)).succeedsWithin(BOUND);

      assertThat(reports.findById(report)).isPresent();
      assertThat(recipientsOf(report)).contains(accountOf(admin), accountOf(otherAdmin));
      held.release();
    }

    sweeper.sweep();

    assertThat(reports.findById(report)).isEmpty();
    assertThat(newsAbout(report)).isEmpty();
  }

  @Test
  @DisplayName("Should delete every old report when there are more than one deletion takes")
  void shouldDeleteEveryOldReportWhenThereAreMoreThanOneDeletionTakes() {
    var shared =
        transactionTemplate.execute(_ ->
            IntStream.rangeClosed(0, PlaybackReportRetentionSweeper.MOST_REPORTS_AT_ONCE)
                .mapToObj(_ -> reports.save(reportOf(viewer.profile(), OLDER_THAN_KEPT)))
                .toList());

    sweeper.sweep();

    assertThat(reports.rowsWithIds(shared)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep what one deletion took when another transaction holds a Notification of the next")
  void shouldKeepWhatOneDeletionTookWhenAnotherTransactionHoldsANotificationOfTheNext()
      throws Exception {
    // A report that an earlier run left behind would take a place in the first deletion.
    sweeper.sweep();
    var older =
        transactionTemplate.execute(_ ->
            IntStream.range(0, PlaybackReportRetentionSweeper.MOST_REPORTS_AT_ONCE)
                .mapToObj(
                    _ -> reports.save(reportOf(viewer.profile(), OLDER_THAN_KEPT.plusDays(1))))
                .toList());
    var last = share(viewer.profile(), OLDER_THAN_KEPT);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var held = lockRow(row("notification", lastNewsAbout(last)))) {
      assertThat(executor.submit(sweeper::sweep)).succeedsWithin(BOUND);

      assertThat(reports.rowsWithIds(older)).isEmpty();
      assertThat(reports.findById(last)).isPresent();
      assertThat(recipientsOf(last)).contains(accountOf(admin), accountOf(otherAdmin));
      held.release();
    }
  }

  // Each one deletes the report and its Notifications. In opposite orders, they would deadlock.
  @Test
  @DisplayName(
      "Should leave a report to the deletion of its Profile when the hourly deletion comes to it"
          + " meanwhile")
  void shouldLeaveAReportToTheDeletionOfItsProfileWhenTheHourlyDeletionComesToItMeanwhile()
      throws Exception {
    var leaving = leavingProfile();
    var report = share(leaving, OLDER_THAN_KEPT);

    var ended =
        WriterRace.<Outcome<?, ?>, Object>builder()
            .jdbc(jdbcTemplate)
            .heldRow(row("notification", lastNewsAbout(report)))
            .first(() -> delete(leaving))
            .second(Executors.callable(sweeper::sweep))
            .secondFinishesWithoutWaiting(true)
            .build()
            .run();

    assertThat(ended.second()).succeedsWithin(BOUND);
    assertThat(ended.first()).succeedsWithin(BOUND).isInstanceOf(Outcome.Accepted.class);
    assertThat(reports.findById(report)).isEmpty();
    assertThat(newsAbout(report)).isEmpty();
  }

  @Test
  @DisplayName("Should delete the Profile when the hourly deletion holds one of its reports")
  void shouldDeleteTheProfileWhenTheHourlyDeletionHoldsOneOfItsReports() {
    var leaving = leavingProfile();
    var report = share(leaving, OLDER_THAN_KEPT);
    var deletion = new AtomicReference<Future<Outcome<?, ?>>>();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      sweeperThatBeforeItDismisses(
              () -> {
                deletion.set(executor.submit(() -> delete(leaving)));
                awaitWaitersBehind(jdbcTemplate, ownBackendPid(), 1);
              })
          .sweep();

      assertThat(deletion.get()).succeedsWithin(BOUND).isInstanceOf(Outcome.Accepted.class);
    }

    assertThat(reports.findById(report)).isEmpty();
    assertThat(newsAbout(report)).isEmpty();
  }

  // PostgreSQL looks for a deadlock after a second, and may end the other transaction.
  @Test
  @DisplayName(
      "Should give up long before PostgreSQL looks for a deadlock when a Notification is held")
  void shouldGiveUpLongBeforePostgresLooksForADeadlockWhenANotificationIsHeld() {
    share(viewer.profile(), OLDER_THAN_KEPT);
    var lockWaitLimit = new AtomicReference<String>();

    sweeperThatBeforeItDismisses(() ->
            lockWaitLimit.set(
                jdbcTemplate.queryForObject(
                    "SELECT current_setting('lock_timeout')", String.class)))
        .sweep();

    assertThat(lockWaitLimit).hasValue("10ms");
  }

  @Test
  @DisplayName(
      "Should leave no Notification to a deleted Account when a report is shared while a"
          + " ServerAdmin deletes it")
  void shouldLeaveNoNotificationToADeletedAccountWhenAReportIsSharedWhileAServerAdminDeletesIt()
      throws Exception {
    // PostgreSQL orders IDs as their text. The share holds the first and waits for the last.
    var inLockOrder =
        Stream.of(admin, otherAdmin)
            .sorted(Comparator.comparing(identity -> identity.account().getId().toString()))
            .toList();
    var leaving = inLockOrder.getFirst();
    var staying = inLockOrder.getLast();

    var ended =
        WriterRace.<UUID, Outcome<?, ?>>builder()
            .jdbc(jdbcTemplate)
            .heldRow(row("user_account", staying.account().getId()))
            .first(() -> share(viewer.profile(), Duration.ZERO))
            .second(() -> accountLifecycle.deleteMyAccount(auth.freshIdentityOf(leaving), "DELETE"))
            .build()
            .run();

    assertThat(ended.second()).succeedsWithin(BOUND).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.first()).succeedsWithin(BOUND);
    assertThat(rows.of(accountOf(leaving))).isEmpty();
    assertThat(rows.of(accountOf(staying))).hasSize(1);
  }

  /** Stores a report of that age and tells the ServerAdmins, as a share does. */
  private UUID share(Profile profile, Duration age) {
    var report = reportOf(profile, age);
    return transactionTemplate.execute(_ -> {
      var id = reports.save(report);
      notifications.reportShared(id, report);
      return id;
    });
  }

  private PlaybackReportRetentionSweeper sweeperThatBeforeItDismisses(Runnable action) {
    ApplicationEventPublisher afterTheAction =
        event -> {
          action.run();
          events.publishEvent(event);
        };
    return new PlaybackReportRetentionSweeper(
        reports,
        new PlaybackReportNotifications(accounts, profiles, reports, afterTheAction),
        transactionTemplate,
        Clock.systemUTC());
  }

  private int ownBackendPid() {
    return Objects.requireNonNull(
        jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
  }

  private static NewPlaybackReport reportOf(Profile profile, Duration age) {
    return newReportBuilder().profileId(profile.getId()).sharedAt(Instant.now().minus(age)).build();
  }

  private Outcome<?, ?> delete(Profile profile) {
    return profileAdministration.deleteProfile(auth.freshIdentityOf(viewer), profile.getId());
  }

  private Profile leavingProfile() {
    return cast.unavailableProfileManagedBy(viewer, ProfileFixture.defaultProfileBuilder());
  }

  private void markRead(TestIdentity reader, UUID report) {
    var news =
        newsAbout(report).stream()
            .filter(row -> row.recipient().equals(accountOf(reader)))
            .map(StoredNotificationRows.Row::id)
            .toList();
    assertThat(news).hasSize(1);
    transactionTemplate.executeWithoutResult(
        _ -> notificationRepository.markRead(accountOf(reader), news, Instant.now()));
  }

  private List<StoredNotificationRows.Row> newsAbout(UUID report) {
    return rows.about(SubjectReference.playbackReport(report));
  }

  private List<RecipientReference> recipientsOf(UUID report) {
    return newsAbout(report).stream().map(StoredNotificationRows.Row::recipient).toList();
  }

  /** The Notification that a dismissal comes to last. */
  private UUID lastNewsAbout(UUID report) {
    var news = newsAbout(report);
    assertThat(news).hasSizeGreaterThan(1);
    return news.getLast().id();
  }

  private RowLockTarget row(String table, UUID id) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(id).build();
  }

  private TestIdentity serverAdminBeside(TestIdentity householdOf) {
    var member = auth.createHouseholdMemberIdentity(householdOf);
    transactionTemplate.executeWithoutResult(
        _ -> assertThat(accounts.tryGrantServerAdmin(member.account().getId())).isTrue());
    return member;
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }

  private static RecipientReference accountOf(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }
}
