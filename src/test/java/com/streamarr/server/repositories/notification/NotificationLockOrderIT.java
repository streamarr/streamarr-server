package com.streamarr.server.repositories.notification;

import static com.streamarr.server.jooq.generated.tables.Notification.NOTIFICATION;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.notification.DismissalSelector;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.jooq.generated.enums.NotificationForm;
import com.streamarr.server.jooq.generated.tables.records.NotificationRecord;
import com.streamarr.server.services.events.notification.ProfileManagementNotificationKinds;
import com.streamarr.server.services.events.notification.ResolveRequestsEvent;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An Account marks a page read while a domain dismisses some of the same Notifications. Statements
 * that lock the same rows in different orders can deadlock, so each locks them in id order.
 */
@Tag("IntegrationTest")
@DisplayName("Notification Lock Order Integration Tests")
class NotificationLockOrderIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final int NOTIFICATIONS = 8;

  // Older than any other test's Notifications, so the deletion of old history finds only these.
  private static final Instant LONG_AGO = Instant.parse("2001-01-01T00:00:00Z");

  @Autowired private NotificationRepository repository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private DSLContext dsl;

  private final List<UUID> ids = idsInOrder();
  private final List<UUID> profiles = idsInOrder();
  private final RecipientReference reader = RecipientReference.account(UUID.randomUUID());

  @AfterEach
  void deleteNotifications() {
    dsl.deleteFrom(NOTIFICATION).where(NOTIFICATION.ID.in(ids)).execute();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Change.class)
  @DisplayName("Should hold no other Notification when a change of several waits for the first")
  void shouldHoldNoOtherNotificationWhenAChangeOfSeveralWaitsForTheFirst(Change change)
      throws Exception {
    change.store(this);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var held = lockRow(rowOf(ids.getFirst()))) {
      var changing =
          executor.submit(() -> transactionTemplate.executeWithoutResult(_ -> change.in(this)));
      awaitWaitersBehind(jdbcTemplate, held.backendPid(), 1);

      assertThat(idsThatNobodyHolds()).containsExactlyElementsOf(ids.subList(1, NOTIFICATIONS));

      held.release();
      assertThat(changing).succeedsWithin(BOUND);
    }
  }

  @Test
  @DisplayName(
      "Should delete the rest without waiting when another transaction holds one old Notification")
  void shouldDeleteTheRestWithoutWaitingWhenAnotherTransactionHoldsOneOldNotification()
      throws Exception {
    storeNewsWithTheLastFirst(LONG_AGO.atOffset(ZoneOffset.UTC));

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var held = lockRow(rowOf(ids.getFirst()))) {
      var deletion =
          executor.submit(() ->
              transactionTemplate.execute(_ ->
                  repository.deleteHistoryBefore(
                      LONG_AGO.plusSeconds(1), Instant.now(), NOTIFICATIONS)));

      assertThat(deletion).succeedsWithin(BOUND).isEqualTo(NOTIFICATIONS - 1);

      held.release();
    }

    assertThat(idsThatNobodyHolds()).containsExactly(ids.getFirst());
  }

  /** Each statement that changes several Notifications and waits for those that are held. */
  enum Change {
    DISMISSAL {
      @Override
      void in(NotificationLockOrderIT test) {
        var subjects =
            test.profiles.stream().map(SubjectReference::profile).collect(Collectors.toSet());
        test.repository.dismiss(DismissalSelector.bySubject(subjects).build());
      }
    },
    MARK {
      @Override
      void in(NotificationLockOrderIT test) {
        test.repository.markRead(test.reader, test.ids, Instant.now());
      }
    },
    DELETION_WITH_THE_RECIPIENT {
      @Override
      void in(NotificationLockOrderIT test) {
        test.repository.deleteOfRecipient(test.reader);
      }
    },
    RESOLUTION {
      @Override
      void store(NotificationLockOrderIT test) {
        test.storeRequestsWithTheLastFirst();
      }

      @Override
      void in(NotificationLockOrderIT test) {
        test.repository.resolve(
            ResolveRequestsEvent.builder()
                .kind(ProfileManagementNotificationKinds.PROFILE_MANAGER_INVITATION_RECEIVED)
                .subject(test.invitation())
                .resolution(RequestResolution.WITHDRAWN)
                .answer(Optional.empty())
                .at(LONG_AGO)
                .build());
      }
    };

    void store(NotificationLockOrderIT test) {
      test.storeNewsWithTheLastFirst(null);
    }

    abstract void in(NotificationLockOrderIT test);
  }

  // Neither the table nor an index over the subjects has the rows in the order of their ids.
  private void storeNewsWithTheLastFirst(OffsetDateTime readAt) {
    IntStream.range(0, NOTIFICATIONS)
        .forEach(place ->
            store(
                place,
                row -> {
                  row.setRecipientId(reader.id());
                  row.setKind(ProfileManagementNotificationKinds.PROFILE_MANAGEMENT_REMOVED.name());
                  row.setForm(NotificationForm.NEWS);
                  row.setSubjectType(SubjectReference.PROFILE_TYPE);
                  row.setSubjectId(profiles.get(place));
                  row.setReadAt(readAt);
                }));
  }

  /** A request about one invitation for each of several Accounts. */
  private void storeRequestsWithTheLastFirst() {
    IntStream.range(0, NOTIFICATIONS)
        .forEach(place ->
            store(
                place,
                row -> {
                  row.setRecipientId(profiles.get(place));
                  row.setKind(
                      ProfileManagementNotificationKinds.PROFILE_MANAGER_INVITATION_RECEIVED
                          .name());
                  row.setForm(NotificationForm.REQUEST);
                  row.setSubjectType(invitation().type());
                  row.setSubjectId(invitation().id());
                }));
  }

  private void store(int place, Consumer<NotificationRecord> values) {
    var at = LONG_AGO.atOffset(ZoneOffset.UTC);
    var row = dsl.newRecord(NOTIFICATION);
    row.setId(ids.get(NOTIFICATIONS - 1 - place));
    row.setRecipientType(reader.type());
    row.setSnapshot(JSONB.jsonb("{\"profileName\": \"Kai\"}"));
    row.setFirstEventAt(at);
    row.setLatestEventAt(at);
    values.accept(row);
    row.insert();
  }

  private SubjectReference invitation() {
    return SubjectReference.profileManagerInvitation(profiles.getFirst());
  }

  private List<UUID> idsThatNobodyHolds() {
    return dsl.select(NOTIFICATION.ID)
        .from(NOTIFICATION)
        .where(NOTIFICATION.ID.in(ids))
        .orderBy(NOTIFICATION.ID)
        .forUpdate()
        .skipLocked()
        .fetch(NOTIFICATION.ID);
  }

  private RowLockTarget rowOf(UUID notificationId) {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("notification")
        .rowId(notificationId)
        .build();
  }

  // PostgreSQL orders ids as their text, and UUID.compareTo does not.
  private static List<UUID> idsInOrder() {
    return Stream.generate(UUID::randomUUID)
        .limit(NOTIFICATIONS)
        .map(UUID::toString)
        .sorted()
        .map(UUID::fromString)
        .toList();
  }
}
