package com.streamarr.server.services.library;

import static com.streamarr.server.jooq.generated.tables.LibraryOperation.LIBRARY_OPERATION;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PagedListContract;
import com.streamarr.server.support.StoredLibraryOperations;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Library operation history paging")
class LibraryOperationHistoryPagedListIT
    extends PagedListContract<LibraryOperation, LibraryOperationHistoryPagedListIT.Scope> {

  private static final Instant LATEST_END = Instant.parse("2026-12-01T12:00:00Z");

  @Autowired private LibraryAdministrationService libraryAdministration;
  @Autowired private LibraryOperationRepository libraryOperations;
  @Autowired private LibraryRepository libraries;
  @Autowired private AuthTestSupport auth;
  @Autowired private DSLContext dsl;
  @Autowired private PlatformTransactionManager transactionManager;

  /** A ServerAdmin and the library whose history the ServerAdmin pages through. */
  record Scope(AuthTestSupport.TestIdentity admin, Library library) {}

  @Override
  protected Scope createScope() {
    return new Scope(
        auth.createAdminIdentity(),
        libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary()));
  }

  @Override
  protected void deleteScope(Scope scope) {
    libraries.deleteById(scope.library().getId());
    auth.deleteIdentity(scope.admin());
  }

  // A higher rank ends earlier, so it sorts later in the history.
  @Override
  protected UUID add(Scope scope, int rank) {
    var scan =
        new StoredLibraryOperations(libraryOperations, transactionManager)
            .storeScan(scope.library().getId());
    var end =
        LibraryOperationEnd.builder()
            .libraryOperationId(scan)
            .conclusion(LibraryOperationConclusion.FINISHED)
            .endedAt(LATEST_END.minusSeconds(rank))
            .build();
    SystemWork.runAsSystemActor(() -> {
      Optional<LibraryOperationConclusion> ended =
          new TransactionTemplate(transactionManager)
              .execute(_ -> libraryOperations.tryEndLibraryOperation(end));
      assertThat(ended).isPresent();
    });
    return scan;
  }

  // The product keeps every ended operation until its library is removed; deleting the row still
  // proves a page continues.
  @Override
  protected void remove(Scope scope, UUID item) {
    dsl.deleteFrom(LIBRARY_OPERATION).where(LIBRARY_OPERATION.ID.eq(item)).execute();
  }

  @Override
  protected ListPage<LibraryOperation> page(Scope scope, PageRequest request) {
    var libraryId = scope.library().getId();
    return libraryAdministration
        .libraryOperationHistoryPages(auth.identityOf(scope.admin()), Map.of(libraryId, request))
        .get(libraryId);
  }

  @Test
  @DisplayName(
      "Should page each library's ended operations from its own position when libraries are paged"
          + " together")
  void shouldPageEachLibrarysEndedOperationsFromItsOwnPositionWhenLibrariesArePagedTogether() {
    var first = createScope();
    var second = createScope();
    try {
      var firstEnded = IntStream.range(0, 3).mapToObj(rank -> add(first, rank)).toList();
      var secondEnded = IntStream.range(0, 3).mapToObj(rank -> add(second, rank)).toList();
      new StoredLibraryOperations(libraryOperations, transactionManager)
          .storeScan(first.library().getId());
      var secondMiddle =
          new Position(new SortValue.OfInstant(LATEST_END.minusSeconds(1)), secondEnded.get(1));
      var requests = new LinkedHashMap<UUID, PageRequest>();
      requests.put(first.library().getId(), from(Optional.empty(), 2));
      requests.put(second.library().getId(), from(Optional.of(secondMiddle), 1));

      var pages =
          libraryAdministration.libraryOperationHistoryPages(
              auth.identityOf(first.admin()), requests);

      assertThat(ids(pages.get(first.library().getId())))
          .containsExactly(firstEnded.get(0), firstEnded.get(1));
      assertThat(ids(pages.get(second.library().getId()))).containsExactly(secondEnded.get(2));
    } finally {
      deleteScope(first);
      deleteScope(second);
    }
  }

  private static PageRequest from(Optional<Position> position, int limit) {
    return PageRequest.builder()
        .position(position)
        .direction(PaginationDirection.FORWARD)
        .limit(limit)
        .build();
  }

  private static List<UUID> ids(ListPage<LibraryOperation> page) {
    return page.rows().stream().map(Row::item).map(LibraryOperation::id).toList();
  }

  @Override
  protected UUID idOf(LibraryOperation operation) {
    return operation.id();
  }

  @Override
  protected SortDirection tieDirection() {
    return SortDirection.DESC;
  }

  @Override
  protected boolean sortValuesCanTie() {
    return true;
  }

  @Override
  protected Optional<Position> positionBeforeArrangedItems(Scope scope) {
    return Optional.empty();
  }

  @Override
  protected Optional<Position> positionAfterArrangedItems(Scope scope) {
    return Optional.empty();
  }
}
