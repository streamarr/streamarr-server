package com.streamarr.server.fakes;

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
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Like the PostgreSQL repository, decides on the library's status and changes it with the
 * operation. Each method runs under one lock, which stands in for the library's row lock.
 */
public class FakeLibraryOperationRepository implements LibraryOperationRepository {

  private final LibraryRepository libraries;
  private final Clock clock;
  private final Map<UUID, LibraryOperation> operations = new LinkedHashMap<>();
  private UUID requester = SystemActor.ID;
  private int historyReads;

  public FakeLibraryOperationRepository(LibraryRepository libraries, Clock clock) {
    this.libraries = libraries;
    this.clock = clock;
  }

  public FakeLibraryOperationRepository(LibraryRepository libraries) {
    this(libraries, Clock.systemUTC());
  }

  /** Forgets every operation and records the System actor as the requester again. */
  public synchronized void reset() {
    operations.clear();
    requester = SystemActor.ID;
    historyReads = 0;
  }

  /** How many history reads were requested; one read serves any number of libraries. */
  public synchronized int historyReads() {
    return historyReads;
  }

  /** Names the account that the next stored operations record as their requester. */
  public synchronized void requestAs(UUID accountId) {
    requester = accountId;
  }

  @Override
  public synchronized StoreOutcome storeLibraryOperation(NewLibraryOperation newLibraryOperation) {
    var library = libraries.findById(newLibraryOperation.libraryId());
    if (library.isEmpty()) {
      return new StoreOutcome.Rejected(new LibraryOperationRejection.LibraryNotFound());
    }

    var rejection = busyRejection(library.get());
    if (rejection.isPresent()) {
      return new StoreOutcome.Rejected(rejection.get());
    }

    var statusBeforeOperation = library.get().getStatus();
    var now = clock.instant();
    var stored = library.get();
    stored.setStatus(newLibraryOperation.kind().busyStatus());
    if (newLibraryOperation.kind() == LibraryOperationKind.SCAN) {
      stored.setScanStartedOn(now);
    }

    libraries.save(stored);
    var operation =
        LibraryOperation.builder()
            .id(UUID.randomUUID())
            .libraryId(newLibraryOperation.libraryId())
            .kind(newLibraryOperation.kind())
            .imageRefreshMode(newLibraryOperation.imageRefreshMode())
            .statusBeforeOperation(statusBeforeOperation)
            .createdBy(requester)
            .createdOn(now)
            .end(Optional.empty())
            .build();
    operations.put(operation.id(), operation);
    return new StoreOutcome.Stored(operation, stored.toBuilder().build());
  }

  @Override
  public synchronized StopOutcome stopLibraryOperation(LibraryOperationStop stop) {
    var library = libraries.findById(stop.libraryId());
    if (library.isEmpty()) {
      return new StopOutcome.Rejected(new LibraryOperationStopRejection.LibraryNotFound());
    }

    var operation = operationFor(stop.libraryId());
    if (operation.isEmpty() || operation.get().kind() != stop.kind()) {
      return new StopOutcome.Rejected(
          new LibraryOperationStopRejection.NotInProgress(
              library.get().getStatus(), operation.map(LibraryOperation::kind)));
    }

    if (operation.get().stopRequested()) {
      return new StopOutcome.AlreadyStored(library.get().toBuilder().build());
    }

    operations.put(operation.get().id(), operation.get().toBuilder().stopRequested(true).build());
    var stopping = library.get();
    stopping.setStatus(LibraryStatus.STOPPING);
    libraries.save(stopping);
    return new StopOutcome.Stored(stopping.toBuilder().build());
  }

  @Override
  public synchronized Optional<LibraryOperationRejection> lockLibraryForLibraryRemoval(
      UUID libraryId) {
    var library = libraries.findById(libraryId);
    if (library.isEmpty()) {
      return Optional.of(new LibraryOperationRejection.LibraryNotFound());
    }

    return busyRejection(library.get());
  }

  @Override
  public synchronized Optional<LibraryOperation> findLibraryOperation(UUID libraryOperationId) {
    return Optional.ofNullable(operations.get(libraryOperationId))
        .filter(operation -> operation.end().isEmpty());
  }

  @Override
  public synchronized Optional<LibraryOperation> findCurrentLibraryOperation(UUID libraryId) {
    return operationFor(libraryId);
  }

  @Override
  public synchronized Map<UUID, List<Row<LibraryOperation>>> endedLibraryOperationsBeyond(
      Map<UUID, Seek> seeks) {
    historyReads++;
    var rows = new LinkedHashMap<UUID, List<Row<LibraryOperation>>>();
    seeks.forEach((libraryId, seek) ->
        rows.put(libraryId, InMemoryKeyset.rowsBeyond(endedRowsOf(libraryId), seek)));
    return rows;
  }

  private List<Row<LibraryOperation>> endedRowsOf(UUID libraryId) {
    return endedOperationsOf(libraryId).stream()
        .map(operation ->
            new Row<>(
                operation,
                new Position(
                    new SortValue.OfInstant(operation.end().orElseThrow().endedAt()),
                    operation.id())))
        .toList();
  }

  @Override
  public synchronized boolean hasStoredStop(UUID libraryOperationId) {
    return findLibraryOperation(libraryOperationId)
        .map(LibraryOperation::stopRequested)
        .orElse(false);
  }

  @Override
  public synchronized boolean tryLockLibraryOperation(UUID libraryOperationId) {
    return findLibraryOperation(libraryOperationId).isPresent();
  }

  @Override
  public synchronized boolean tryLockLibraryWithoutLibraryOperation(UUID libraryId) {
    return libraries.existsById(libraryId) && operationFor(libraryId).isEmpty();
  }

  @Override
  public synchronized Optional<LibraryOperationConclusion> tryEndLibraryOperation(
      LibraryOperationEnd end) {
    var open = findLibraryOperation(end.libraryOperationId());
    if (open.isEmpty()) {
      return Optional.empty();
    }

    var operation = open.get();
    var conclusion = end.conclusion();
    if (operation.stopRequested()) {
      conclusion = conclusion.afterStop();
    }

    operations.put(
        operation.id(),
        operation.toBuilder()
            .end(Optional.of(new LibraryOperationEnd(operation.id(), conclusion, end.endedAt())))
            .build());

    var library = libraries.findById(operation.libraryId()).orElseThrow();
    library.setStatus(conclusion.libraryStatus(operation.statusBeforeOperation()));
    if (operation.kind() == LibraryOperationKind.SCAN) {
      library.setScanCompletedOn(end.endedAt());
    }

    libraries.save(library);
    return Optional.of(conclusion);
  }

  /** The open operations. */
  public synchronized List<LibraryOperation> libraryOperations() {
    return new ArrayList<>(
        operations.values().stream().filter(operation -> operation.end().isEmpty()).toList());
  }

  /** The library's open operation. */
  public synchronized Optional<LibraryOperation> operationFor(UUID libraryId) {
    return libraryOperations().stream()
        .filter(operation -> operation.libraryId().equals(libraryId))
        .findFirst();
  }

  /** The library's ended operations, in the order they were stored. */
  public synchronized List<LibraryOperation> endedOperationsOf(UUID libraryId) {
    return operations.values().stream()
        .filter(operation -> operation.libraryId().equals(libraryId))
        .filter(operation -> operation.end().isPresent())
        .toList();
  }

  // Like the database, it decides on the status. A busy library always has its operation.
  private Optional<LibraryOperationRejection> busyRejection(Library library) {
    return switch (library.getStatus()) {
      case HEALTHY, UNHEALTHY -> Optional.empty();
      case SCANNING, REFRESHING, STOPPING ->
          Optional.of(
              new LibraryOperationRejection.LibraryBusy(
                  library.getStatus(), operationFor(library.getId()).orElseThrow().kind()));
    };
  }
}
