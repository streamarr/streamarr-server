package com.streamarr.server.repositories;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryOperationStop;
import com.streamarr.server.domain.LibraryOperationStopRejection;
import com.streamarr.server.domain.NewLibraryOperation;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * Stores, reads and ends library operations. Every writer locks the library's row first and the
 * operation's row second, so the library's status and its open operation change together.
 */
public interface LibraryOperationRepository {

  /**
   * Decides on the library's row in the caller's transaction: an idle library shows the operation's
   * busy status and stores it; a busy or missing library is refused.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  StoreOutcome storeLibraryOperation(NewLibraryOperation newLibraryOperation);

  /**
   * Stores a ServerAdmin's stop with the running operation of the requested kind and gives the
   * library {@code STOPPING}, in the caller's transaction. A stop already stored changes nothing.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  StopOutcome stopLibraryOperation(LibraryOperationStop stop);

  /**
   * Locks the library's row for removeLibrary in the caller's transaction, so no operation can
   * start before the removal commits.
   *
   * @return the reason the library cannot be removed now, if any
   */
  Optional<LibraryOperationRejection> lockLibraryForLibraryRemoval(UUID libraryId);

  /** The operation while it is open; empty once it has ended. */
  Optional<LibraryOperation> findLibraryOperation(UUID libraryOperationId);

  /** The library's open operation, also while a stop is stored with it. */
  Optional<LibraryOperation> findCurrentLibraryOperation(UUID libraryId);

  /**
   * Each library's ended operations beyond its seek, ordered by end time, then ID, keyed by
   * library. Seeks that differ only in position share one query.
   */
  Map<UUID, List<Row<LibraryOperation>>> endedLibraryOperationsBeyond(Map<UUID, Seek> seeks);

  /**
   * Reads whether a ServerAdmin's stop is stored with the operation, as every execution of the
   * operation does before it admits a task.
   *
   * @return false when no stop is stored or the operation has ended
   */
  boolean hasStoredStop(UUID libraryOperationId);

  /**
   * Shares the operation's key in the caller's transaction, so no end stores itself meanwhile while
   * a stop can still be stored. False when an execution already ended the operation.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  boolean tryLockLibraryOperation(UUID libraryOperationId);

  /**
   * Shares the library's row in the caller's transaction, behind any end that holds it, and returns
   * true when the library exists and no operation runs.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  boolean tryLockLibraryWithoutLibraryOperation(UUID libraryId);

  /**
   * Stores the end with the operation and gives the library its conclusion's status, in the
   * caller's transaction; a stored stop turns a finished operation into a stopped one. Empty when
   * another execution already ended it.
   */
  Optional<LibraryOperationConclusion> tryEndLibraryOperation(LibraryOperationEnd end);

  /** What {@link #storeLibraryOperation} decided. */
  sealed interface StoreOutcome {

    /**
     * @param library the library as the storing transaction left it, detached from any persistence
     *     context
     */
    record Stored(@NonNull LibraryOperation libraryOperation, @NonNull Library library)
        implements StoreOutcome {}

    record Rejected(@NonNull LibraryOperationRejection rejection) implements StoreOutcome {}
  }

  /** What {@link #stopLibraryOperation} decided. */
  sealed interface StopOutcome {

    /**
     * The request stored the stop.
     *
     * @param library the library as the stopping transaction left it, already {@code STOPPING}
     */
    record Stored(@NonNull Library library) implements StopOutcome {}

    /**
     * An earlier request stored the stop, so the library is unchanged.
     *
     * @param library the library, already {@code STOPPING}
     */
    record AlreadyStored(@NonNull Library library) implements StopOutcome {}

    record Rejected(@NonNull LibraryOperationStopRejection rejection) implements StopOutcome {}
  }
}
