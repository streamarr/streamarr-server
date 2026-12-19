package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.Library.LIBRARY;
import static com.streamarr.server.jooq.generated.tables.LibraryOperation.LIBRARY_OPERATION;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryOperationStop;
import com.streamarr.server.domain.LibraryOperationStopRejection;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.NewLibraryOperation;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.jooq.generated.tables.records.LibraryOperationRecord;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class JooqLibraryOperationRepository implements LibraryOperationRepository {

  // A start, a stop, an end and removeLibrary each hold the library's row for a few statements, so
  // a longer wait means a stuck transaction, and the request fails as busy instead of hanging.
  private static final Duration LIBRARY_ROW_LOCK_TIMEOUT = Duration.ofSeconds(5);

  private static final Condition OPEN = LIBRARY_OPERATION.ENDED_AT.isNull();

  private static final Keyset<OffsetDateTime> BY_END =
      Keyset.<OffsetDateTime>builder()
          .sortValue(LIBRARY_OPERATION.ENDED_AT)
          .itemId(LIBRARY_OPERATION.ID)
          .build();

  private final DSLContext dsl;
  private final EntityManager entityManager;
  private final PostgresTransactionLocks transactionLocks;

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public StoreOutcome storeLibraryOperation(NewLibraryOperation newLibraryOperation) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT, () -> storeUnderLibraryLock(newLibraryOperation));
  }

  private StoreOutcome storeUnderLibraryLock(NewLibraryOperation newLibraryOperation) {
    var libraryId = newLibraryOperation.libraryId();
    var status = lockLibraryStatus(libraryId);
    if (status.isEmpty()) {
      return new StoreOutcome.Rejected(new LibraryOperationRejection.LibraryNotFound());
    }

    if (isBusy(status.get())) {
      return new StoreOutcome.Rejected(busy(libraryId, status.get()));
    }

    var library = markLibraryBusy(newLibraryOperation);
    var operation =
        dsl.insertInto(LIBRARY_OPERATION)
            .set(LIBRARY_OPERATION.ID, UUID.randomUUID())
            .set(LIBRARY_OPERATION.LIBRARY_ID, libraryId)
            .set(LIBRARY_OPERATION.KIND, toJooq(newLibraryOperation.kind()))
            .set(
                LIBRARY_OPERATION.IMAGE_REFRESH_MODE,
                newLibraryOperation
                    .imageRefreshMode()
                    .map(JooqLibraryOperationRepository::toJooq)
                    .orElse(null))
            .set(LIBRARY_OPERATION.STATUS_BEFORE_OPERATION, toJooq(status.get()))
            .returning()
            .fetchSingle();
    return new StoreOutcome.Stored(toLibraryOperation(operation), library);
  }

  private Library markLibraryBusy(NewLibraryOperation newLibraryOperation) {
    var update =
        dsl.update(LIBRARY).set(LIBRARY.STATUS, toJooq(newLibraryOperation.kind().busyStatus()));
    if (newLibraryOperation.kind() == LibraryOperationKind.SCAN) {
      update = update.set(LIBRARY.SCAN_STARTED_ON, DSL.currentOffsetDateTime());
    }

    update.where(LIBRARY.ID.eq(newLibraryOperation.libraryId())).execute();
    return currentLibrary(newLibraryOperation.libraryId());
  }

  // The entity carries the audit columns that the trigger filled. The update bypassed the
  // persistence context, so a copy the transaction already holds is refreshed from the row.
  private Library currentLibrary(UUID libraryId) {
    var library = entityManager.find(Library.class, libraryId);
    entityManager.refresh(library);
    return library;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public StopOutcome stopLibraryOperation(LibraryOperationStop stop) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT, () -> stopUnderLibraryLock(stop));
  }

  private StopOutcome stopUnderLibraryLock(LibraryOperationStop stop) {
    var libraryId = stop.libraryId();
    var status = lockLibraryStatus(libraryId);
    if (status.isEmpty()) {
      return new StopOutcome.Rejected(new LibraryOperationStopRejection.LibraryNotFound());
    }

    var operation = openLibraryOperation(libraryId);
    if (operation.isEmpty() || operation.get().kind() != stop.kind()) {
      return new StopOutcome.Rejected(
          new LibraryOperationStopRejection.NotInProgress(
              status.get(), operation.map(LibraryOperation::kind)));
    }

    if (operation.get().stopRequested()) {
      return new StopOutcome.AlreadyStored(currentLibrary(libraryId));
    }

    dsl.update(LIBRARY_OPERATION)
        .set(LIBRARY_OPERATION.STOP_REQUESTED, true)
        .where(LIBRARY_OPERATION.ID.eq(operation.get().id()))
        .execute();
    dsl.update(LIBRARY)
        .set(LIBRARY.STATUS, toJooq(LibraryStatus.STOPPING))
        .where(LIBRARY.ID.eq(libraryId))
        .execute();
    return new StopOutcome.Stored(currentLibrary(libraryId));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<LibraryOperationRejection> lockLibraryForLibraryRemoval(UUID libraryId) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT,
        () -> {
          var status = lockLibraryStatus(libraryId);
          if (status.isEmpty()) {
            return Optional.of(new LibraryOperationRejection.LibraryNotFound());
          }

          if (isBusy(status.get())) {
            return Optional.of(busy(libraryId, status.get()));
          }

          return Optional.empty();
        });
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<LibraryOperation> findLibraryOperation(UUID libraryOperationId) {
    return dsl.selectFrom(LIBRARY_OPERATION)
        .where(LIBRARY_OPERATION.ID.eq(libraryOperationId))
        .and(OPEN)
        .fetchOptional()
        .map(JooqLibraryOperationRepository::toLibraryOperation);
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<LibraryOperation> findCurrentLibraryOperation(UUID libraryId) {
    return openLibraryOperation(libraryId);
  }

  private Optional<LibraryOperation> openLibraryOperation(UUID libraryId) {
    return dsl.selectFrom(LIBRARY_OPERATION)
        .where(LIBRARY_OPERATION.LIBRARY_ID.eq(libraryId))
        .and(OPEN)
        .fetchOptional()
        .map(JooqLibraryOperationRepository::toLibraryOperation);
  }

  @Override
  @Transactional(readOnly = true)
  public Map<UUID, List<Row<LibraryOperation>>> endedLibraryOperationsBeyond(
      Map<UUID, Seek> seeks) {
    var rows = new LinkedHashMap<UUID, List<Row<LibraryOperation>>>();
    seeks.keySet().forEach(libraryId -> rows.put(libraryId, new ArrayList<>()));
    // The filtered table leaves open operations out before each library's rows are ranked.
    var ended = LIBRARY_OPERATION.where(LIBRARY_OPERATION.ENDED_AT.isNotNull());
    for (var query : BY_END.rowsBeyondEach(dsl, ended, LIBRARY_OPERATION.LIBRARY_ID, seeks)) {
      query
          .fetch()
          .forEach(fetched -> {
            var operation = toLibraryOperation(fetched.into(LIBRARY_OPERATION));
            rows.get(operation.libraryId())
                .add(new Row<>(operation, BY_END.rowOf(fetched).position()));
          });
    }

    return rows;
  }

  @Override
  @Transactional(readOnly = true)
  public boolean hasStoredStop(UUID libraryOperationId) {
    return dsl.fetchExists(
        LIBRARY_OPERATION,
        LIBRARY_OPERATION
            .ID
            .eq(libraryOperationId)
            .and(OPEN)
            .and(LIBRARY_OPERATION.STOP_REQUESTED));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean tryLockLibraryOperation(UUID libraryOperationId) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT,
        () ->
            dsl.select(LIBRARY_OPERATION.ID)
                .from(LIBRARY_OPERATION)
                .where(LIBRARY_OPERATION.ID.eq(libraryOperationId))
                .and(OPEN)
                .forKeyShare()
                .fetchOptional()
                .isPresent());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean tryLockLibraryWithoutLibraryOperation(UUID libraryId) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT,
        () -> {
          var library =
              dsl.select(LIBRARY.ID)
                  .from(LIBRARY)
                  .where(LIBRARY.ID.eq(libraryId))
                  .forShare()
                  .fetchOptional();
          return library.isPresent()
              && !dsl.fetchExists(
                  LIBRARY_OPERATION, LIBRARY_OPERATION.LIBRARY_ID.eq(libraryId).and(OPEN));
        });
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<LibraryOperationConclusion> tryEndLibraryOperation(LibraryOperationEnd end) {
    return transactionLocks.withLockWaitLimit(
        LIBRARY_ROW_LOCK_TIMEOUT, () -> tryEndUnderLibraryLock(end));
  }

  // The stop is read under the library's row lock, so a stop that committed before the end always
  // decides the conclusion. FOR UPDATE makes the end wait for every holder of the operation's key
  // share, which a plain update of non-key columns would not.
  private Optional<LibraryOperationConclusion> tryEndUnderLibraryLock(LibraryOperationEnd end) {
    var libraryId = findLibraryIdOfLibraryOperation(end.libraryOperationId());
    if (libraryId.isEmpty()) {
      return Optional.empty();
    }

    lockLibraryStatus(libraryId.get());
    var open =
        dsl.selectFrom(LIBRARY_OPERATION)
            .where(LIBRARY_OPERATION.ID.eq(end.libraryOperationId()))
            .and(OPEN)
            .forUpdate()
            .fetchOptional();
    if (open.isEmpty()) {
      return Optional.empty();
    }

    var operation = toLibraryOperation(open.get());
    var conclusion = end.conclusion();
    if (operation.stopRequested()) {
      conclusion = conclusion.afterStop();
    }

    dsl.update(LIBRARY_OPERATION)
        .set(LIBRARY_OPERATION.ENDED_AT, end.endedAt().atOffset(ZoneOffset.UTC))
        .set(LIBRARY_OPERATION.CONCLUSION, toJooq(conclusion))
        .where(LIBRARY_OPERATION.ID.eq(operation.id()))
        .execute();
    var update =
        dsl.update(LIBRARY)
            .set(
                LIBRARY.STATUS,
                toJooq(conclusion.libraryStatus(operation.statusBeforeOperation())));
    if (operation.kind() == LibraryOperationKind.SCAN) {
      update = update.set(LIBRARY.SCAN_COMPLETED_ON, end.endedAt().atOffset(ZoneOffset.UTC));
    }

    update.where(LIBRARY.ID.eq(libraryId.get())).execute();
    return Optional.of(conclusion);
  }

  private Optional<UUID> findLibraryIdOfLibraryOperation(UUID libraryOperationId) {
    return dsl.select(LIBRARY_OPERATION.LIBRARY_ID)
        .from(LIBRARY_OPERATION)
        .where(LIBRARY_OPERATION.ID.eq(libraryOperationId))
        .fetchOptional(LIBRARY_OPERATION.LIBRARY_ID);
  }

  private Optional<LibraryStatus> lockLibraryStatus(UUID libraryId) {
    return dsl.select(LIBRARY.STATUS)
        .from(LIBRARY)
        .where(LIBRARY.ID.eq(libraryId))
        .forUpdate()
        .fetchOptional(LIBRARY.STATUS)
        .map(status -> LibraryStatus.valueOf(status.getLiteral()));
  }

  // A busy library always has its open operation, because the start and the end change both in
  // one transaction under the library's row lock.
  private LibraryOperationRejection busy(UUID libraryId, LibraryStatus status) {
    var runningKind =
        dsl.select(LIBRARY_OPERATION.KIND)
            .from(LIBRARY_OPERATION)
            .where(LIBRARY_OPERATION.LIBRARY_ID.eq(libraryId))
            .and(OPEN)
            .fetchSingle(LIBRARY_OPERATION.KIND);
    return new LibraryOperationRejection.LibraryBusy(status, toDomain(runningKind));
  }

  private static boolean isBusy(LibraryStatus status) {
    return switch (status) {
      case SCANNING, REFRESHING, STOPPING -> true;
      case HEALTHY, UNHEALTHY -> false;
    };
  }

  private static LibraryOperation toLibraryOperation(LibraryOperationRecord row) {
    return LibraryOperation.builder()
        .id(row.getId())
        .libraryId(row.getLibraryId())
        .kind(toDomain(row.getKind()))
        .imageRefreshMode(
            Optional.ofNullable(row.getImageRefreshMode())
                .map(mode -> ImageRefreshMode.valueOf(mode.getLiteral())))
        .statusBeforeOperation(LibraryStatus.valueOf(row.getStatusBeforeOperation().getLiteral()))
        .stopRequested(row.getStopRequested())
        .createdBy(row.getCreatedBy())
        .createdOn(row.getCreatedOn().toInstant())
        .end(
            Optional.ofNullable(row.getEndedAt())
                .map(endedAt ->
                    LibraryOperationEnd.builder()
                        .libraryOperationId(row.getId())
                        .conclusion(
                            LibraryOperationConclusion.valueOf(row.getConclusion().getLiteral()))
                        .endedAt(endedAt.toInstant())
                        .build()))
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static LibraryOperationKind toDomain(
      com.streamarr.server.jooq.generated.enums.LibraryOperationKind kind) {
    return LibraryOperationKind.valueOf(kind.getLiteral());
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.LibraryOperationKind toJooq(
      LibraryOperationKind kind) {
    return com.streamarr.server.jooq.generated.enums.LibraryOperationKind.lookupLiteral(
        kind.name());
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.LibraryStatus toJooq(
      LibraryStatus status) {
    return com.streamarr.server.jooq.generated.enums.LibraryStatus.lookupLiteral(status.name());
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.LibraryOperationConclusion toJooq(
      LibraryOperationConclusion conclusion) {
    return com.streamarr.server.jooq.generated.enums.LibraryOperationConclusion.lookupLiteral(
        conclusion.name());
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.ImageRefreshMode toJooq(
      ImageRefreshMode mode) {
    return com.streamarr.server.jooq.generated.enums.ImageRefreshMode.lookupLiteral(mode.name());
  }
}
