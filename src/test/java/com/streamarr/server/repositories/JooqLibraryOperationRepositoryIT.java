package com.streamarr.server.repositories;

import static com.streamarr.server.domain.LibraryOperationKind.REFRESH;
import static com.streamarr.server.domain.LibraryOperationKind.SCAN;
import static com.streamarr.server.domain.media.ImageRefreshMode.PRESERVE;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryBackend;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryOperationStop;
import com.streamarr.server.domain.LibraryOperationStopRejection;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.NewLibraryOperation;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import com.streamarr.server.repositories.LibraryOperationRepository.StopOutcome;
import com.streamarr.server.repositories.LibraryOperationRepository.StoreOutcome;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.PostgresLockTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.HeldRowLock;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("jOOQ library operation repository integration tests")
class JooqLibraryOperationRepositoryIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(20);

  @TempDir Path tempDir;

  @Autowired private LibraryOperationRepository libraryOperations;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;

  private Library library;

  @AfterEach
  void tearDown() {
    if (library != null) {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName("Should end nothing and leave the library unchanged when the operation is unknown")
  void shouldEndNothingAndLeaveTheLibraryUnchangedWhenTheOperationIsUnknown() {
    library = createLibrary();

    var ended = endAsSystemActor(finishedEnd(UUID.randomUUID()));

    assertThat(ended).isEmpty();
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName(
      "Should end the operation exactly once when two executions end it behind the library's row")
  void shouldEndTheOperationExactlyOnceWhenTwoExecutionsEndItBehindTheLibrarysRow()
      throws Exception {
    library = createLibrary();
    var operation = storeScan(library);
    var end = finishedEnd(operation.id());

    try (var heldLibrary = lockLibraryRow(library);
        var firstEnd = BoundedTask.start(() -> endAsSystemActor(end));
        var secondEnd = startBehind(heldLibrary, () -> endAsSystemActor(end))) {
      awaitWaitersBehind(jdbcTemplate, heldLibrary.backendPid(), 2);
      heldLibrary.release();

      assertThat(firstEnd.await(BOUND)).contains(LibraryOperationConclusion.FINISHED);
      assertThat(secondEnd.await(BOUND)).isEmpty();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
    assertThat(libraryOperations.findLibraryOperation(operation.id())).isEmpty();
    assertThat(libraryRepository.findById(library.getId()).orElseThrow().getScanCompletedOn())
        .isNotNull();
    assertThat(historyOf(library)).extracting(LibraryOperation::id).containsExactly(operation.id());
  }

  @Test
  @DisplayName(
      "Should keep the operation with its requester, start, end time and conclusion when the"
          + " operation ends")
  void shouldKeepTheOperationWithItsRequesterStartEndTimeAndConclusionWhenTheOperationEnds() {
    library = createLibrary();
    var scan = storeScan(library);
    var end = finishedEnd(scan.id());

    endAsSystemActor(end);

    assertThat(historyOf(library))
        .singleElement()
        .isEqualTo(scan.toBuilder().end(Optional.of(end)).build());
    assertThat(libraryOperations.findCurrentLibraryOperation(library.getId())).isEmpty();
    Boolean locked =
        new TransactionTemplate(transactionManager)
            .execute(_ -> libraryOperations.tryLockLibraryOperation(scan.id()));
    assertThat(locked).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse a competing scan naming the open refresh and stop the refresh when an earlier"
          + " scan has ended")
  void shouldRefuseACompetingScanAndStopTheOpenRefreshWhenAnEarlierScanHasEnded() {
    library = createLibrary();
    var scan = storeScan(library);
    endAsSystemActor(finishedEnd(scan.id()));
    var refresh = storeRefresh(library);

    var competing = storeOutcome(NewLibraryOperation.scan(library.getId()));
    var stop = stopAsSystemActor(new LibraryOperationStop(library.getId(), REFRESH));

    assertThat(competing)
        .isEqualTo(
            new StoreOutcome.Rejected(
                new LibraryOperationRejection.LibraryBusy(LibraryStatus.REFRESHING, REFRESH)));
    assertThat(stop).isInstanceOf(StopOutcome.Stored.class);
    assertThat(libraryOperations.findCurrentLibraryOperation(library.getId()))
        .hasValueSatisfying(current -> {
          assertThat(current.id()).isEqualTo(refresh.id());
          assertThat(current.stopRequested()).isTrue();
          assertThat(current.end()).isEmpty();
        });
    assertThat(historyOf(library)).extracting(LibraryOperation::id).containsExactly(scan.id());
  }

  @Test
  @DisplayName(
      "Should store the stop, show the library STOPPING and keep the status before the scan when a"
          + " running scan is stopped")
  void shouldStoreTheStopAndShowTheLibraryStoppingWhenARunningScanIsStopped() {
    library = createLibrary(LibraryStatus.UNHEALTHY);
    var scan = storeScan(library);

    var outcome = stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));

    assertThat(outcome).isInstanceOf(StopOutcome.Stored.class);
    assertThat(((StopOutcome.Stored) outcome).library().getStatus())
        .isEqualTo(LibraryStatus.STOPPING);
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.STOPPING);
    assertThat(libraryOperations.findLibraryOperation(scan.id()))
        .hasValueSatisfying(stored -> {
          assertThat(stored.stopRequested()).isTrue();
          assertThat(stored.statusBeforeOperation()).isEqualTo(LibraryStatus.UNHEALTHY);
        });
    assertThat(libraryOperations.hasStoredStop(scan.id())).isTrue();
  }

  @Test
  @DisplayName("Should return the library unchanged as AlreadyStored when a stop repeats")
  void shouldReturnTheLibraryUnchangedAsAlreadyStoredWhenAStopRepeats() {
    library = createLibrary();
    storeScan(library);
    stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));
    var stopped = libraryRepository.findById(library.getId()).orElseThrow();

    var outcome = stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));

    assertThat(outcome).isInstanceOf(StopOutcome.AlreadyStored.class);
    var returned = ((StopOutcome.AlreadyStored) outcome).library();
    assertThat(returned.getStatus()).isEqualTo(LibraryStatus.STOPPING);
    assertThat(returned.getLastModifiedOn()).isEqualTo(stopped.getLastModifiedOn());
  }

  @Test
  @DisplayName(
      "Should reject the stop naming the running kind and store nothing when the stop names the"
          + " other kind")
  void shouldRejectTheStopNamingTheRunningKindWhenTheStopNamesTheOtherKind() {
    library = createLibrary();
    var refresh = storeRefresh(library);

    var outcome = stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));

    assertThat(outcome)
        .isEqualTo(
            new StopOutcome.Rejected(
                new LibraryOperationStopRejection.NotInProgress(
                    LibraryStatus.REFRESHING, Optional.of(LibraryOperationKind.REFRESH))));
    assertThat(libraryOperations.hasStoredStop(refresh.id())).isFalse();
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.REFRESHING);
  }

  @Test
  @DisplayName("Should reject the stop when the library is idle or missing")
  void shouldRejectTheStopWhenTheLibraryIsIdleOrMissing() {
    library = createLibrary();

    var idle = stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));
    var missing = stopAsSystemActor(new LibraryOperationStop(UUID.randomUUID(), SCAN));

    assertThat(idle)
        .isEqualTo(
            new StopOutcome.Rejected(
                new LibraryOperationStopRejection.NotInProgress(
                    LibraryStatus.HEALTHY, Optional.empty())));
    assertThat(missing)
        .isEqualTo(new StopOutcome.Rejected(new LibraryOperationStopRejection.LibraryNotFound()));
    assertThat(libraryOperations.hasStoredStop(UUID.randomUUID())).isFalse();
  }

  @Test
  @DisplayName(
      "Should conclude STOPPED and return the library to its status before the scan when a"
          + " stopped scan finishes")
  void shouldConcludeStoppedAndReturnTheLibraryToItsStatusBeforeTheScanWhenAStoppedScanFinishes() {
    library = createLibrary(LibraryStatus.UNHEALTHY);
    var scan = storeScan(library);
    stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));

    var ended = endAsSystemActor(finishedEnd(scan.id()));

    assertThat(ended).contains(LibraryOperationConclusion.STOPPED);
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(libraryOperations.findLibraryOperation(scan.id())).isEmpty();
    assertThat(libraryOperations.hasStoredStop(scan.id())).isFalse();
    assertThat(historyOf(library))
        .flatExtracting(stopped -> stopped.end().stream().toList())
        .extracting(LibraryOperationEnd::conclusion)
        .containsExactly(LibraryOperationConclusion.STOPPED);
  }

  @Test
  @DisplayName("Should conclude FAILED with the library UNHEALTHY when a stopped scan fails")
  void shouldConcludeFailedWithTheLibraryUnhealthyWhenAStoppedScanFails() {
    library = createLibrary();
    var scan = storeScan(library);
    stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN));

    var end =
        LibraryOperationEnd.builder()
            .libraryOperationId(scan.id())
            .conclusion(LibraryOperationConclusion.FAILED)
            .endedAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
            .build();

    var ended = endAsSystemActor(end);

    assertThat(ended).contains(LibraryOperationConclusion.FAILED);
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(historyOf(library))
        .singleElement()
        .isEqualTo(scan.toBuilder().stopRequested(true).end(Optional.of(end)).build());
  }

  @Test
  @DisplayName(
      "Should conclude STOPPED when a stop waits behind the library's row and commits before the"
          + " end reads the operation")
  void shouldConcludeStoppedWhenAStopCommitsBeforeTheEndReadsTheOperation() throws Exception {
    library = createLibrary();
    var scan = storeScan(library);

    try (var heldLibrary = lockLibraryRow(library);
        var stop =
            BoundedTask.start(
                () -> stopAsSystemActor(new LibraryOperationStop(library.getId(), SCAN)));
        var end = startBehind(heldLibrary, () -> endAsSystemActor(finishedEnd(scan.id())))) {
      awaitWaitersBehind(jdbcTemplate, heldLibrary.backendPid(), 2);
      heldLibrary.release();

      assertThat(stop.await(BOUND)).isInstanceOf(StopOutcome.Stored.class);
      assertThat(end.await(BOUND)).contains(LibraryOperationConclusion.STOPPED);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName(
      "Should refuse a second open operation and an end time without a conclusion when PostgreSQL"
          + " is asked to store either")
  void shouldRefuseASecondOpenOperationAndAnEndTimeWithoutAConclusionWhenAskedToStoreEither() {
    library = createLibrary();
    var scan = storeScan(library);

    var secondOpen =
        catchThrowable(() ->
            writeAsSystemActor(
                "INSERT INTO library_operation (id, library_id, kind, status_before_operation)"
                    + " VALUES (?, ?, 'SCAN', 'HEALTHY')",
                UUID.randomUUID(),
                library.getId()));
    var endTimeAlone =
        catchThrowable(() ->
            writeAsSystemActor(
                "UPDATE library_operation SET ended_at = now() WHERE id = ?", scan.id()));

    assertThat(secondOpen)
        .isInstanceOf(DuplicateKeyException.class)
        .hasMessageContaining("library_operation_open_library_id_key");
    assertThat(endTimeAlone)
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("library_operation_end_check");
    assertThat(libraryOperations.findCurrentLibraryOperation(library.getId())).contains(scan);
  }

  @Test
  @DisplayName(
      "Should keep the operation open and the library busy when the end's transaction rolls back")
  void shouldKeepTheOperationOpenAndTheLibraryBusyWhenTheEndsTransactionRollsBack() {
    library = createLibrary();
    var scan = storeScan(library);

    SystemWork.runAsSystemActor(() ->
        new TransactionTemplate(transactionManager)
            .executeWithoutResult(transaction -> {
              assertThat(libraryOperations.tryEndLibraryOperation(finishedEnd(scan.id())))
                  .contains(LibraryOperationConclusion.FINISHED);
              transaction.setRollbackOnly();
            }));

    assertThat(libraryOperations.findCurrentLibraryOperation(library.getId())).contains(scan);
    assertThat(statusOf(library)).isEqualTo(LibraryStatus.SCANNING);
    assertThat(historyOf(library)).isEmpty();
  }

  @Test
  @DisplayName("Should return the library with its row's audit columns when a scan is stored")
  void shouldReturnTheLibraryWithItsRowsAuditColumnsWhenAScanIsStored() {
    library = createLibrary();

    var stored = storedLibrary(() -> libraryOperations.storeLibraryOperation(scanOf(library)));

    var row = libraryRepository.findById(library.getId()).orElseThrow();
    assertThat(stored.getCreatedBy()).isNotNull().isEqualTo(row.getCreatedBy());
    assertThat(stored.getCreatedOn()).isNotNull().isEqualTo(row.getCreatedOn());
    assertThat(stored.getLastModifiedBy()).isNotNull().isEqualTo(row.getLastModifiedBy());
    assertThat(stored.getLastModifiedOn())
        .isEqualTo(row.getLastModifiedOn())
        .isAfter(row.getCreatedOn());
  }

  @Test
  @DisplayName(
      "Should return the library as the scan's start left it when the transaction saved the"
          + " library first")
  void shouldReturnTheLibraryAsTheScansStartLeftItWhenTheTransactionSavedTheLibraryFirst() {
    var stored =
        storedLibrary(() -> {
          library = createLibrary();
          return libraryOperations.storeLibraryOperation(scanOf(library));
        });

    var row = libraryRepository.findById(library.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo(LibraryStatus.SCANNING);
    assertThat(stored.getScanStartedOn()).isNotNull().isEqualTo(row.getScanStartedOn());
    assertThat(stored.getCreatedOn()).isNotNull().isEqualTo(row.getCreatedOn());
    assertThat(stored.getLastModifiedOn()).isNotNull().isEqualTo(row.getLastModifiedOn());
  }

  private Library storedLibrary(Supplier<StoreOutcome> store) {
    var outcome = new TransactionTemplate(transactionManager).execute(_ -> store.get());
    return switch (outcome) {
      case StoreOutcome.Stored(_, var stored) -> stored;
      case StoreOutcome.Rejected(var rejection) ->
          throw new AssertionError("The scan was not stored: " + rejection);
      case null -> throw new AssertionError("The store returned nothing");
    };
  }

  private static NewLibraryOperation scanOf(Library scanned) {
    return NewLibraryOperation.scan(scanned.getId());
  }

  private Optional<LibraryOperationConclusion> endAsSystemActor(LibraryOperationEnd end) {
    var ended = new AtomicReference<Optional<LibraryOperationConclusion>>();
    SystemWork.runAsSystemActor(() ->
        ended.set(
            new TransactionTemplate(transactionManager)
                .execute(_ -> libraryOperations.tryEndLibraryOperation(end))));
    return ended.get();
  }

  private StopOutcome stopAsSystemActor(LibraryOperationStop stop) {
    var outcome = new AtomicReference<StopOutcome>();
    SystemWork.runAsSystemActor(() ->
        outcome.set(
            new TransactionTemplate(transactionManager)
                .execute(_ -> libraryOperations.stopLibraryOperation(stop))));
    return outcome.get();
  }

  private void writeAsSystemActor(String sql, Object... arguments) {
    SystemWork.runAsSystemActor(() ->
        new TransactionTemplate(transactionManager)
            .executeWithoutResult(_ -> jdbcTemplate.update(sql, arguments)));
  }

  private LibraryOperation storeRefresh(Library refreshed) {
    return stored(storeOutcome(NewLibraryOperation.refresh(refreshed.getId(), PRESERVE)));
  }

  private LibraryOperation storeScan(Library scanned) {
    return stored(storeOutcome(NewLibraryOperation.scan(scanned.getId())));
  }

  private StoreOutcome storeOutcome(NewLibraryOperation newLibraryOperation) {
    return new TransactionTemplate(transactionManager)
        .execute(_ -> libraryOperations.storeLibraryOperation(newLibraryOperation));
  }

  private static LibraryOperation stored(StoreOutcome outcome) {
    return switch (outcome) {
      case StoreOutcome.Stored(var stored, _) -> stored;
      case StoreOutcome.Rejected(var rejection) ->
          throw new AssertionError("The operation was not stored: " + rejection);
      case null -> throw new AssertionError("The store returned nothing");
    };
  }

  private List<LibraryOperation> historyOf(Library inspected) {
    var seek =
        Seek.builder()
            .order(
                ListOrder.builder()
                    .valueKind(SortValueKind.INSTANT)
                    .direction(SortDirection.DESC)
                    .build())
            .position(Optional.empty())
            .direction(PaginationDirection.FORWARD)
            .limit(10)
            .build();
    return libraryOperations
        .endedLibraryOperationsBeyond(Map.of(inspected.getId(), seek))
        .get(inspected.getId())
        .stream()
        .map(Row::item)
        .toList();
  }

  // PostgreSQL stores microseconds.
  private static LibraryOperationEnd finishedEnd(UUID libraryOperationId) {
    return LibraryOperationEnd.builder()
        .libraryOperationId(libraryOperationId)
        .conclusion(LibraryOperationConclusion.FINISHED)
        .endedAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
        .build();
  }

  // PostgreSQL queues row-lock waiters in arrival order, so the second end starts only after the
  // first end waits behind the held row.
  private <T> BoundedTask<T> startBehind(HeldRowLock heldLibrary, Callable<T> end) {
    awaitWaitersBehind(jdbcTemplate, heldLibrary.backendPid(), 1);
    return BoundedTask.start(end);
  }

  private HeldRowLock lockLibraryRow(Library locked) throws SQLException {
    return PostgresLockTestSupport.lockRow(
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("library")
            .rowId(locked.getId())
            .build());
  }

  private Library createLibrary() {
    return createLibrary(LibraryStatus.HEALTHY);
  }

  private Library createLibrary(LibraryStatus status) {
    return libraryRepository.saveAndFlush(
        Library.builder()
            .name("Movies")
            .filepathUri(tempDir.toUri().toString())
            .backend(LibraryBackend.LOCAL)
            .status(status)
            .type(MediaType.MOVIE)
            .externalAgentStrategy(ExternalAgentStrategy.TMDB)
            .build());
  }

  private LibraryStatus statusOf(Library inspected) {
    return libraryRepository.findById(inspected.getId()).orElseThrow().getStatus();
  }
}
