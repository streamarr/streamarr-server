package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;

import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PagedListContract;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.jooq.DSLContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Playback Report Paged List Integration Tests")
class PlaybackReportPagedListIT
    extends PagedListContract<PlaybackReport, PlaybackReportPagedListIT.Scope> {

  private static final UUID LOWEST_ID = new UUID(0, 0);
  // Future share times: the retention sweep, which can fire during the suite, never deletes them.
  private static final Instant EARLIEST_WINDOW = Instant.parse("2100-01-01T00:00:00Z");

  @Autowired private PlaybackReportAdministrationService playbackReports;
  @Autowired private PlaybackReportRepository repository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private AuthTestSupport auth;

  /**
   * A ServerAdmin, the viewer who shares the reports, and a time no other test's reports share:
   * rank 0 was shared then, and each higher rank one second earlier.
   */
  record Scope(
      AuthTestSupport.TestIdentity admin,
      AuthTestSupport.TestIdentity viewer,
      Instant newestSharedAt) {}

  @Override
  protected Scope createScope() {
    var newest =
        EARLIEST_WINDOW.plus(
            ThreadLocalRandom.current().nextLong(1, 10L * 365 * 24 * 60 * 60), ChronoUnit.SECONDS);
    return new Scope(auth.createAdminIdentity(), auth.createIdentity(), newest);
  }

  // Deleting the viewer's Profile deletes its reports.
  @Override
  protected void deleteScope(Scope scope) {
    auth.deleteIdentity(scope.viewer());
    auth.deleteIdentity(scope.admin());
  }

  @Override
  protected UUID add(Scope scope, int rank) {
    var report =
        newReportBuilder()
            .sharedAt(scope.newestSharedAt().minusSeconds(rank))
            .profileId(scope.viewer().profile().getId())
            .build();
    return transactionTemplate.execute(_ -> repository.save(report));
  }

  // The retention sweep removes a report from the list.
  @Override
  protected void remove(Scope scope, UUID item) {
    dsl.deleteFrom(PLAYBACK_REPORT).where(PLAYBACK_REPORT.ID.eq(item)).execute();
  }

  @Override
  protected ListPage<PlaybackReport> page(Scope scope, PageRequest request) {
    return playbackReports.playbackReports(auth.identityOf(scope.admin()), request);
  }

  @Override
  protected UUID idOf(PlaybackReport report) {
    return report.stored().id();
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
    return Optional.of(
        new Position(new SortValue.OfInstant(scope.newestSharedAt().plusSeconds(1)), LOWEST_ID));
  }

  @Override
  protected Optional<Position> positionAfterArrangedItems(Scope scope) {
    return Optional.of(
        new Position(new SortValue.OfInstant(scope.newestSharedAt().minusSeconds(10)), LOWEST_ID));
  }
}
