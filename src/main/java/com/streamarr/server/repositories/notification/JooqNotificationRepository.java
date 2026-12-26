package com.streamarr.server.repositories.notification;

import static com.streamarr.server.jooq.generated.tables.Notification.NOTIFICATION;
import static org.jooq.impl.DSL.arrayGet;
import static org.jooq.impl.DSL.cast;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.excluded;
import static org.jooq.impl.DSL.function;
import static org.jooq.impl.DSL.greatest;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.jsonbGetAttributeAsText;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.unnest;
import static org.jooq.impl.DSL.val;
import static org.jooq.impl.DSL.when;

import com.streamarr.server.domain.notification.ChangedNotification;
import com.streamarr.server.domain.notification.DismissalSelector;
import com.streamarr.server.domain.notification.NewsUpdate;
import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.NotificationKinds;
import com.streamarr.server.domain.notification.NotificationTell;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.ResolvedRequests;
import com.streamarr.server.domain.notification.StoredNotification;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.jooq.generated.enums.NotificationForm;
import com.streamarr.server.jooq.generated.enums.RequestResolution;
import com.streamarr.server.jooq.generated.tables.records.NotificationRecord;
import com.streamarr.server.repositories.Keyset;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertOnDuplicateStep;
import org.jooq.JSONB;
import org.jooq.Record1;
import org.jooq.Record3;
import org.jooq.SelectSeekStep1;
import org.jooq.impl.SQLDataType;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqNotificationRepository implements NotificationRepository {

  // The unique indexes over each recipient's Notifications of a kind about a subject: one unread
  // news, and one request.
  private static final List<Field<?>> RECIPIENT_KIND_AND_SUBJECT =
      List.of(
          NOTIFICATION.RECIPIENT_TYPE,
          NOTIFICATION.RECIPIENT_ID,
          NOTIFICATION.KIND,
          NOTIFICATION.SUBJECT_TYPE,
          NOTIFICATION.SUBJECT_ID);

  private static final Keyset<OffsetDateTime> NEWEST_FIRST =
      Keyset.<OffsetDateTime>builder()
          .sortValue(NOTIFICATION.LATEST_EVENT_AT)
          .itemId(NOTIFICATION.ID)
          .build();

  private final DSLContext dsl;
  private final NotificationKinds kinds;

  @Override
  public List<ChangedNotification> tellNews(NotificationTell tell) {
    var laterOrSame = excluded(NOTIFICATION.LATEST_EVENT_AT).ge(NOTIFICATION.LATEST_EVENT_AT);
    return rowsFor(tell)
        .onConflict(RECIPIENT_KIND_AND_SUBJECT)
        .where(
            NOTIFICATION.FORM.eq(inline(NotificationForm.NEWS)).and(NOTIFICATION.READ_AT.isNull()))
        .doUpdate()
        .set(NOTIFICATION.SNAPSHOT, updatedSnapshot(tell.kind().newsUpdate(), laterOrSame))
        .set(
            NOTIFICATION.LATEST_EVENT_AT,
            greatest(NOTIFICATION.LATEST_EVENT_AT, excluded(NOTIFICATION.LATEST_EVENT_AT)))
        .returningResult(NOTIFICATION.ID, NOTIFICATION.RECIPIENT_TYPE, NOTIFICATION.RECIPIENT_ID)
        .fetch(JooqNotificationRepository::changed);
  }

  @Override
  public List<ChangedNotification> tellRequests(NotificationTell tell) {
    return rowsFor(tell)
        .onConflict(RECIPIENT_KIND_AND_SUBJECT)
        .where(NOTIFICATION.FORM.eq(inline(NotificationForm.REQUEST)))
        .doNothing()
        .returningResult(NOTIFICATION.ID, NOTIFICATION.RECIPIENT_TYPE, NOTIFICATION.RECIPIENT_ID)
        .fetch(JooqNotificationRepository::changed);
  }

  @Override
  public List<ChangedNotification> resolve(ResolvedRequests resolution) {
    var at = val(resolution.at().atOffset(ZoneOffset.UTC));
    var beforeTheExpiry = NOTIFICATION.EXPIRES_AT.isNull().or(at.lt(NOTIFICATION.EXPIRES_AT));
    var resolved = RequestResolution.valueOf(resolution.resolution().name());
    var unresolved =
        NOTIFICATION
            .KIND
            .eq(resolution.kind().name())
            .and(NOTIFICATION.SUBJECT_TYPE.eq(resolution.subject().type()))
            .and(NOTIFICATION.SUBJECT_ID.eq(resolution.subject().id()))
            .and(NOTIFICATION.FORM.eq(inline(NotificationForm.REQUEST)))
            .and(NOTIFICATION.RESOLUTION.isNull());
    return dsl.update(NOTIFICATION)
        .set(
            NOTIFICATION.RESOLUTION,
            when(beforeTheExpiry, inline(resolved)).otherwise(inline(RequestResolution.EXPIRED)))
        .set(NOTIFICATION.RESOLVED_AT, when(beforeTheExpiry, at).otherwise(NOTIFICATION.EXPIRES_AT))
        .set(NOTIFICATION.SNAPSHOT, snapshotAnswering(resolution, beforeTheExpiry))
        .where(NOTIFICATION.ID.in(idsInLockOrder(unresolved).forUpdate()))
        .returningResult(NOTIFICATION.ID, NOTIFICATION.RECIPIENT_TYPE, NOTIFICATION.RECIPIENT_ID)
        .fetch(JooqNotificationRepository::changed);
  }

  @Override
  public List<ChangedNotification> dismiss(DismissalSelector selector) {
    var dismissed =
        selected(selector.targets())
            .and(
                selector
                    .recipient()
                    .map(JooqNotificationRepository::ofRecipient)
                    .orElse(noCondition()))
            .and(ofKinds(selector.kinds()))
            .and(selector.form().map(JooqNotificationRepository::ofForm).orElse(noCondition()));
    return dsl.deleteFrom(NOTIFICATION)
        .where(NOTIFICATION.ID.in(idsInLockOrder(dismissed).forUpdate()))
        .returningResult(NOTIFICATION.ID, NOTIFICATION.RECIPIENT_TYPE, NOTIFICATION.RECIPIENT_ID)
        .fetch(JooqNotificationRepository::changed);
  }

  @Override
  public void deleteOfRecipient(RecipientReference recipient) {
    dsl.deleteFrom(NOTIFICATION)
        .where(NOTIFICATION.ID.in(idsInLockOrder(ofRecipient(recipient)).forUpdate()))
        .execute();
  }

  @Override
  public int deleteHistoryBefore(Instant cutoff, Instant now, int limit) {
    var agedHistory =
        NOTIFICATION.LATEST_EVENT_AT.lt(cutoff.atOffset(ZoneOffset.UTC)).and(historyAt(now));
    return dsl.deleteFrom(NOTIFICATION)
        .where(
            NOTIFICATION.ID.in(idsInLockOrder(agedHistory).limit(limit).forUpdate().skipLocked()))
        .execute();
  }

  @Override
  public List<Row<StoredNotification>> rowsOfRecipient(RecipientReference recipient, Seek seek) {
    return NEWEST_FIRST
        .rowsBeyond(dsl.selectFrom(NOTIFICATION), readableOf(recipient), seek)
        .fetch(this::rowOf);
  }

  @Override
  public List<Row<StoredNotification>> rowsOfRecipientWithIds(
      RecipientReference recipient, Collection<UUID> notificationIds) {
    // Not only the kinds this server knows: a Notification left out here reads as dismissed.
    return dsl.selectFrom(NOTIFICATION)
        .where(ofRecipient(recipient))
        .and(NOTIFICATION.ID.in(notificationIds))
        .fetch(this::rowOf);
  }

  @Override
  public int countUnread(RecipientReference recipient, Instant now) {
    return dsl.fetchCount(NOTIFICATION, readableOf(recipient).and(unreadAt(now)));
  }

  @Override
  public List<ChangedNotification> markRead(
      RecipientReference recipient, Collection<UUID> notificationIds, Instant now) {
    var marked = readableOf(recipient).and(NOTIFICATION.ID.in(notificationIds)).and(unreadAt(now));
    return dsl.update(NOTIFICATION)
        .set(NOTIFICATION.READ_AT, now.atOffset(ZoneOffset.UTC))
        .where(NOTIFICATION.ID.in(idsInLockOrder(marked).forUpdate()))
        .returningResult(NOTIFICATION.ID, NOTIFICATION.RECIPIENT_TYPE, NOTIFICATION.RECIPIENT_ID)
        .fetch(JooqNotificationRepository::changed);
  }

  // Statements that lock some of the same Notifications in different orders can deadlock, such as a
  // mark of a page and a dismissal. So a statement that changes several locks them by id first.
  private static SelectSeekStep1<Record1<UUID>, UUID> idsInLockOrder(Condition condition) {
    return select(NOTIFICATION.ID).from(NOTIFICATION).where(condition).orderBy(NOTIFICATION.ID);
  }

  // Unread at the instant: not marked read, not resolved by an event, and, for a request, before
  // its expiry. News has no expiry.
  private static Condition unreadAt(Instant now) {
    return NOTIFICATION
        .READ_AT
        .isNull()
        .and(NOTIFICATION.RESOLUTION.isNull())
        .and(
            NOTIFICATION
                .EXPIRES_AT
                .isNull()
                .or(NOTIFICATION.EXPIRES_AT.gt(now.atOffset(ZoneOffset.UTC))));
  }

  // History at the instant: news that its recipient read, and a request that an event resolved or
  // whose expiry has passed. History never stops being history.
  private static Condition historyAt(Instant now) {
    var readNews =
        NOTIFICATION.FORM.eq(inline(NotificationForm.NEWS)).and(NOTIFICATION.READ_AT.isNotNull());
    var resolvedOrExpiredRequest =
        NOTIFICATION
            .FORM
            .eq(inline(NotificationForm.REQUEST))
            .and(
                NOTIFICATION
                    .RESOLUTION
                    .isNotNull()
                    .or(NOTIFICATION.EXPIRES_AT.le(now.atOffset(ZoneOffset.UTC))));
    return readNews.or(resolvedOrExpiredRequest);
  }

  private Row<StoredNotification> rowOf(NotificationRecord stored) {
    return new Row<>(storedOf(stored), NEWEST_FIRST.rowOf(stored).position());
  }

  private StoredNotification storedOf(NotificationRecord stored) {
    var kind =
        kinds
            .kindNamed(stored.getKind())
            .orElseThrow(() ->
                new IllegalStateException(
                    "No Notification kind is named %s".formatted(stored.getKind())));
    return StoredNotification.builder()
        .id(stored.getId())
        .recipient(new RecipientReference(stored.getRecipientType(), stored.getRecipientId()))
        .kind(kind)
        .subject(new SubjectReference(stored.getSubjectType(), stored.getSubjectId()))
        .snapshot(SnapshotJson.read(kind, stored.getSnapshot()))
        .createdAt(stored.getFirstEventAt().toInstant())
        .latestEventAt(stored.getLatestEventAt().toInstant())
        .readAt(instantOf(stored.getReadAt()))
        .resolution(
            Optional.ofNullable(stored.getResolution())
                .map(JooqNotificationRepository::domainResolutionOf))
        .resolvedAt(instantOf(stored.getResolvedAt()))
        .expiresAt(instantOf(stored.getExpiresAt()))
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.domain.notification.RequestResolution domainResolutionOf(
      RequestResolution stored) {
    return com.streamarr.server.domain.notification.RequestResolution.valueOf(stored.name());
  }

  private static Optional<Instant> instantOf(OffsetDateTime stored) {
    return Optional.ofNullable(stored).map(OffsetDateTime::toInstant);
  }

  private static Condition selected(DismissalSelector.Targets targets) {
    return switch (targets) {
      case DismissalSelector.ById(var notificationIds) -> NOTIFICATION.ID.in(notificationIds);
      case DismissalSelector.BySubject(var subjects) ->
          row(NOTIFICATION.SUBJECT_TYPE, NOTIFICATION.SUBJECT_ID)
              .in(subjects.stream().map(subject -> row(subject.type(), subject.id())).toList());
    };
  }

  // While servers are upgraded one by one, a newer one may store a kind that this one cannot read.
  private Condition readableOf(RecipientReference recipient) {
    return ofRecipient(recipient).and(NOTIFICATION.KIND.in(kinds.names()));
  }

  private static Condition ofRecipient(RecipientReference recipient) {
    return NOTIFICATION
        .RECIPIENT_TYPE
        .eq(recipient.type())
        .and(NOTIFICATION.RECIPIENT_ID.eq(recipient.id()));
  }

  // No kind named narrows to none: every kind.
  private static Condition ofKinds(Set<NotificationKind> kinds) {
    if (kinds.isEmpty()) {
      return noCondition();
    }

    return NOTIFICATION.KIND.in(kinds.stream().map(NotificationKind::name).toList());
  }

  private static Condition ofForm(DismissalSelector.DismissedForm form) {
    return switch (form) {
      case NEWS -> NOTIFICATION.FORM.eq(inline(NotificationForm.NEWS));
      case UNRESOLVED_REQUESTS ->
          NOTIFICATION
              .FORM
              .eq(inline(NotificationForm.REQUEST))
              .and(NOTIFICATION.RESOLUTION.isNull());
    };
  }

  // A decision made before the expiry joins its answer to the snapshot, under the name every
  // request kind's snapshot gives it.
  private static Field<JSONB> snapshotAnswering(
      ResolvedRequests resolution, Condition beforeTheExpiry) {
    return resolution
        .answer()
        .map(answer ->
            when(beforeTheExpiry, withAnswer(answer.name())).otherwise(NOTIFICATION.SNAPSHOT))
        .orElse(NOTIFICATION.SNAPSHOT);
  }

  private static Field<JSONB> withAnswer(String answer) {
    return function(
        "jsonb_set",
        SQLDataType.JSONB,
        NOTIFICATION.SNAPSHOT,
        val(new String[] {SnapshotJson.ANSWER}, SQLDataType.CLOB.array()),
        function("to_jsonb", SQLDataType.JSONB, cast(val(answer), SQLDataType.CLOB)));
  }

  // The later event's snapshot, or the stored one when the arriving event is the earlier; a kind
  // that adds figures then adds the arriving event's figures to the stored ones, either way.
  private static Field<JSONB> updatedSnapshot(NewsUpdate update, Condition laterOrSame) {
    var later = when(laterOrSame, excluded(NOTIFICATION.SNAPSHOT)).otherwise(NOTIFICATION.SNAPSHOT);
    return switch (update) {
      case NewsUpdate.Replace _ -> later;
      case NewsUpdate.AddFigures(var figures) -> withFiguresAdded(later, figures);
    };
  }

  private static Field<JSONB> withFiguresAdded(Field<JSONB> snapshot, Set<String> figures) {
    var added = snapshot;
    for (var figure : figures.stream().sorted().toList()) {
      added = withFigureAdded(added, figure);
    }

    return added;
  }

  private static Field<JSONB> withFigureAdded(Field<JSONB> snapshot, String figure) {
    var sum =
        figureOf(NOTIFICATION.SNAPSHOT, figure)
            .plus(figureOf(excluded(NOTIFICATION.SNAPSHOT), figure));
    return function(
        "jsonb_set",
        SQLDataType.JSONB,
        snapshot,
        val(new String[] {figure}, SQLDataType.CLOB.array()),
        function("to_jsonb", SQLDataType.JSONB, sum));
  }

  // A figure that a snapshot lacks counts as zero.
  private static Field<Long> figureOf(Field<JSONB> snapshot, String figure) {
    return coalesce(
        cast(jsonbGetAttributeAsText(snapshot, figure), SQLDataType.BIGINT), inline(0L));
  }

  // The tell's event is a new Notification's first and latest event; an update in place moves only
  // the latest. The recipients arrive as one table, each id beside its place in the list, whose
  // type is at the same place, so a tell runs one statement whatever its recipients, none included.
  private InsertOnDuplicateStep<NotificationRecord> rowsFor(NotificationTell tell) {
    var recipients = List.copyOf(tell.recipients());
    var told =
        unnest(recipients.stream().map(RecipientReference::id).toArray(UUID[]::new))
            .withOrdinality()
            .as("told", "recipient_id", "position");
    var types = val(recipients.stream().map(RecipientReference::type).toArray(String[]::new));
    var kind = tell.kind();
    var at = tell.at().atOffset(ZoneOffset.UTC);
    var expiresAt = tell.subjectExpiresAt().map(expiry -> expiry.atOffset(ZoneOffset.UTC));
    return dsl.insertInto(
            NOTIFICATION,
            NOTIFICATION.RECIPIENT_TYPE,
            NOTIFICATION.RECIPIENT_ID,
            NOTIFICATION.KIND,
            NOTIFICATION.FORM,
            NOTIFICATION.SUBJECT_TYPE,
            NOTIFICATION.SUBJECT_ID,
            NOTIFICATION.SNAPSHOT,
            NOTIFICATION.FIRST_EVENT_AT,
            NOTIFICATION.LATEST_EVENT_AT,
            NOTIFICATION.EXPIRES_AT)
        .select(
            select(
                    arrayGet(types, told.field("position", Integer.class)),
                    told.field("recipient_id", UUID.class),
                    val(kind.name(), NOTIFICATION.KIND),
                    val(NotificationForm.valueOf(kind.form().name()), NOTIFICATION.FORM),
                    val(tell.subject().type(), NOTIFICATION.SUBJECT_TYPE),
                    val(tell.subject().id(), NOTIFICATION.SUBJECT_ID),
                    val(SnapshotJson.write(tell.snapshot()), NOTIFICATION.SNAPSHOT),
                    val(at, NOTIFICATION.FIRST_EVENT_AT),
                    val(at, NOTIFICATION.LATEST_EVENT_AT),
                    val(expiresAt.orElse(null), NOTIFICATION.EXPIRES_AT))
                .from(told));
  }

  private static ChangedNotification changed(Record3<UUID, String, UUID> row) {
    return new ChangedNotification(
        row.value1(), new RecipientReference(row.value2(), row.value3()));
  }
}
