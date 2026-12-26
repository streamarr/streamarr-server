package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackReportFixture.decidedPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackReportFixture.messageOf;
import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakePlaybackReportRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.playbackreport.MarkPlaybackReportReadRejection.PlaybackReportMissing;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Playback Report Administration Service Tests")
class PlaybackReportAdministrationServiceTest {

  private static final Instant NOW = Instant.parse("2026-11-04T20:00:00Z");
  private static final AuthenticatedIdentity ADMIN =
      AuthenticatedIdentityFixture.accountScopedBuilder().build();

  private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(ADMIN);
  private final FakePlaybackReportRepository repository = new FakePlaybackReportRepository();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackReportAdministrationService service =
      new PlaybackReportAdministrationService(
          authorization,
          repository,
          new PlaybackReportList(repository),
          new MutableClock(now),
          events);

  @Test
  @DisplayName("Should list the reports newest first when a ServerAdmin reads them")
  void shouldListTheReportsNewestFirstWhenAServerAdminReadsThem() {
    var older = shareAt(NOW.minusSeconds(60));
    var newest = shareAt(NOW);
    var oldest = shareAt(NOW.minusSeconds(120));

    var page = service.playbackReports(ADMIN, firstPage(2));

    assertThat(page.rows())
        .extracting(row -> row.item().stored().id())
        .containsExactly(newest, older)
        .doesNotContain(oldest);
    assertThat(page.hasNextPage()).isTrue();
  }

  @Test
  @DisplayName("Should return the report with what the server decided when a ServerAdmin opens it")
  void shouldReturnTheReportWithWhatTheServerDecidedWhenAServerAdminOpensIt() {
    var decided = decidedPlaybackBuilder().requestedChoice(VideoQuality.ORIGINAL).build();
    var id = repository.save(newReportBuilder().decidedPlayback(messageOf(decided)).build());

    var report = service.playbackReport(ADMIN, id).orElseThrow();

    assertThat(report.stored()).isEqualTo(repository.findById(id).orElseThrow());
    assertThat(report.decided()).isEqualTo(decided);
  }

  @Test
  @DisplayName("Should return no report when none has the ID")
  void shouldReturnNoReportWhenNoneHasTheId() {
    shareAt(NOW);

    assertThat(service.playbackReport(ADMIN, UUID.randomUUID())).isEmpty();
  }

  @Test
  @DisplayName("Should count only the unread reports when one is marked read")
  void shouldCountOnlyTheUnreadReportsWhenOneIsMarkedRead() {
    var read = shareAt(NOW);
    shareAt(NOW);
    shareAt(NOW);

    accepted(service.markPlaybackReportRead(ADMIN, read));

    assertThat(service.unreadPlaybackReportCount(ADMIN)).isEqualTo(2);
  }

  @Test
  @DisplayName("Should keep the first read time when a report is marked read again")
  void shouldKeepTheFirstReadTimeWhenAReportIsMarkedReadAgain() {
    var id = shareAt(NOW);

    var first = accepted(service.markPlaybackReportRead(ADMIN, id));
    now.updateAndGet(instant -> instant.plus(Duration.ofHours(1)));
    var again = accepted(service.markPlaybackReportRead(ADMIN, id));

    assertThat(first.stored().readAt()).contains(NOW);
    assertThat(again.stored().readAt()).contains(NOW);
  }

  @Test
  @DisplayName("Should answer that the report is missing when no report has the ID to mark")
  void shouldAnswerThatTheReportIsMissingWhenNoReportHasTheIdToMark() {
    var outcome = service.markPlaybackReportRead(ADMIN, UUID.randomUUID());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackReportMissing());
  }

  @Test
  @DisplayName("Should announce only the first mark when a report is marked read twice")
  void shouldAnnounceOnlyTheFirstMarkWhenAReportIsMarkedReadTwice() {
    var id = shareAt(NOW);

    accepted(service.markPlaybackReportRead(ADMIN, id));
    accepted(service.markPlaybackReportRead(ADMIN, id));

    assertThat(events.getEventsOfType(PlaybackReportsChangedEvent.class))
        .containsExactly(new PlaybackReportsChangedEvent(List.of(id)));
  }

  @Test
  @DisplayName("Should announce nothing when no report has the ID to mark")
  void shouldAnnounceNothingWhenNoReportHasTheIdToMark() {
    service.markPlaybackReportRead(ADMIN, UUID.randomUUID());

    assertThat(events.getEventsOfType(PlaybackReportsChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should refuse each read and the mark when the caller is no ServerAdmin")
  void shouldRefuseEachReadAndTheMarkWhenTheCallerIsNoServerAdmin() {
    var id = shareAt(NOW);
    authorization.denyAll();

    assertThat(
            List.<ThrowingCallable>of(
                () -> service.requireViewPlaybackReports(ADMIN),
                () -> service.playbackReports(ADMIN, firstPage(1)),
                () -> service.playbackReport(ADMIN, id),
                () -> service.unreadPlaybackReportCount(ADMIN),
                () -> service.changedPlaybackReports(ADMIN, Set.of(id)),
                () -> service.markPlaybackReportRead(ADMIN, id)))
        .hasSize(6)
        .allSatisfy(call -> assertThatThrownBy(call).isInstanceOf(AccessDeniedException.class));
    assertThat(authorization.recordedIntents())
        .containsExactly(
            new Intent.ViewPlaybackReports(),
            new Intent.ViewPlaybackReports(),
            new Intent.ViewPlaybackReports(),
            new Intent.ViewPlaybackReports(),
            new Intent.ViewPlaybackReports(),
            new Intent.MarkPlaybackReportRead());
    assertThat(repository.findById(id).orElseThrow().readAt()).isEmpty();
  }

  private UUID shareAt(Instant sharedAt) {
    return repository.save(newReportBuilder().sharedAt(sharedAt).build());
  }

  private static PageRequest firstPage(int limit) {
    return new PageRequest(Optional.empty(), PaginationDirection.FORWARD, limit);
  }
}
