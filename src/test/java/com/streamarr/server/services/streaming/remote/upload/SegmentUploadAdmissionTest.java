package com.streamarr.server.services.streaming.remote.upload;

import static com.streamarr.server.services.streaming.remote.upload.SegmentUploadTickets.admitted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fakes.MutableClock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Segment Upload Admission Tests")
class SegmentUploadAdmissionTest {

  private static final UUID WORKER_A = UUID.randomUUID();
  private static final UUID WORKER_B = UUID.randomUUID();

  @Test
  @DisplayName("Should not inflate slot capacity when a ticket is closed repeatedly")
  void shouldNotInflateSlotCapacityWhenATicketIsClosedRepeatedly() {
    var admission = new SegmentUploadAdmission(1, 100, 8);
    var ticket = admitted(admission.tryAdmit(UUID.randomUUID()));

    ticket.close();
    ticket.close();

    assertThat(admission.tryAdmit(UUID.randomUUID()))
        .isInstanceOf(SegmentUploadAdmission.Admitted.class);
    assertThat(admission.tryAdmit(UUID.randomUUID()))
        .isInstanceOf(SegmentUploadAdmission.FleetLimitReached.class);
  }

  @Test
  @DisplayName("Should reject a non-positive byte reservation when admitting an upload")
  void shouldRejectANonPositiveByteReservationWhenAdmittingUpload() {
    var admission = new SegmentUploadAdmission(1, 100, 8);
    try (var ticket = admitted(admission.tryAdmit(UUID.randomUUID()))) {
      assertThatThrownBy(() -> ticket.tryReserve(-50)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> ticket.tryReserve(0)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  @DisplayName("Should enforce the shared byte budget across tickets when admitting an upload")
  void shouldEnforceTheSharedByteBudgetAcrossTicketsWhenAdmittingUpload() {
    var admission = new SegmentUploadAdmission(4, 100, 8);
    var first = admitted(admission.tryAdmit(UUID.randomUUID()));
    var second = admitted(admission.tryAdmit(UUID.randomUUID()));
    var third = admitted(admission.tryAdmit(UUID.randomUUID()));

    assertThat(first.tryReserve(60)).isTrue();
    assertThat(second.tryReserve(41)).isFalse();
    assertThat(third.tryReserve(40)).isTrue();

    first.close();
    assertThat(second.tryReserve(60)).isTrue();
  }

  @Test
  @DisplayName("Should release the byte reservation together with the slot when a ticket closes")
  void shouldReleaseTheByteReservationTogetherWithTheSlotWhenATicketCloses() {
    var admission = new SegmentUploadAdmission(2, 100, 8);
    var ticket = admitted(admission.tryAdmit(UUID.randomUUID()));
    assertThat(ticket.tryReserve(100)).isTrue();

    ticket.close();

    try (var successor = admitted(admission.tryAdmit(UUID.randomUUID()))) {
      assertThat(successor.tryReserve(100)).isTrue();
    }
  }

  @Test
  @DisplayName("Should refuse a reservation when the ticket is closed")
  void shouldRefuseAReservationWhenTheTicketIsClosed() {
    var admission = new SegmentUploadAdmission(1, 100, 8);
    var ticket = admitted(admission.tryAdmit(UUID.randomUUID()));
    ticket.close();

    assertThatThrownBy(() -> ticket.tryReserve(10)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("Should cap the uploads one worker can hold concurrently when admitting an upload")
  void shouldCapTheUploadsOneWorkerCanHoldConcurrentlyWhenAdmittingUpload() {
    var admission = new SegmentUploadAdmission(8, 100, 2);

    assertThat(admission.tryAdmit(WORKER_A)).isInstanceOf(SegmentUploadAdmission.Admitted.class);
    assertThat(admission.tryAdmit(WORKER_A)).isInstanceOf(SegmentUploadAdmission.Admitted.class);

    assertThat(admission.tryAdmit(WORKER_A))
        .isInstanceOf(SegmentUploadAdmission.WorkerLimitReached.class);
  }

  @Test
  @DisplayName(
      "Should keep one worker's wedged uploads from starving the rest of the fleet when admitting an upload")
  void shouldKeepOneWorkersWedgedUploadsFromStarvingTheFleetWhenAdmittingUpload() {
    var admission = new SegmentUploadAdmission(8, 100, 2);
    // Worker A opens its whole allowance and never closes either ticket.
    admitted(admission.tryAdmit(WORKER_A));
    admitted(admission.tryAdmit(WORKER_A));

    assertThat(admission.tryAdmit(WORKER_B)).isInstanceOf(SegmentUploadAdmission.Admitted.class);
  }

  @Test
  @DisplayName("Should return a worker's allowance when its ticket is closed")
  void shouldReturnAWorkersAllowanceWhenItsTicketIsClosed() {
    var admission = new SegmentUploadAdmission(8, 100, 1);
    var ticket = admitted(admission.tryAdmit(WORKER_A));
    assertThat(admission.tryAdmit(WORKER_A))
        .isInstanceOf(SegmentUploadAdmission.WorkerLimitReached.class);

    ticket.close();
    ticket.close();

    assertThat(admission.tryAdmit(WORKER_A)).isInstanceOf(SegmentUploadAdmission.Admitted.class);
    assertThat(admission.tryAdmit(WORKER_A))
        .isInstanceOf(SegmentUploadAdmission.WorkerLimitReached.class);
  }

  @Test
  @DisplayName(
      "Should still bound total concurrent uploads across all workers when admitting an upload")
  void shouldStillBoundTotalConcurrentUploadsAcrossAllWorkersWhenAdmittingUpload() {
    var admission = new SegmentUploadAdmission(2, 100, 2);
    admitted(admission.tryAdmit(WORKER_A));
    admitted(admission.tryAdmit(WORKER_A));

    assertThat(admission.tryAdmit(WORKER_B))
        .isInstanceOf(SegmentUploadAdmission.FleetLimitReached.class);
  }

  @Test
  @DisplayName(
      "Should reclaim an upload that outlived its deadline without completing when admitting an upload")
  void shouldReclaimAnUploadThatOutlivedItsDeadlineWithoutCompletingWhenAdmittingUpload() {
    var clock = new MutableClock();
    var admission = new SegmentUploadAdmission(1, 100, 8, Duration.ofSeconds(30), clock);
    // A stream that sent metadata and then stopped: slot taken, bytes reserved, never closed.
    var abandoned = admitted(admission.tryAdmit(WORKER_A));
    assertThat(abandoned.tryReserve(100)).isTrue();
    assertThat(admission.tryAdmit(WORKER_B))
        .isInstanceOf(SegmentUploadAdmission.FleetLimitReached.class);

    clock.advance(Duration.ofSeconds(31));

    try (var successor = admitted(admission.tryAdmit(WORKER_B))) {
      assertThat(successor.tryReserve(100))
          .as("the abandoned reservation must be reclaimed, not merely its slot")
          .isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should not reclaim an upload that is still inside its deadline when admitting an upload")
  void shouldNotReclaimAnUploadThatIsStillInsideItsDeadlineWhenAdmittingUpload() {
    var clock = new MutableClock();
    var admission = new SegmentUploadAdmission(1, 100, 8, Duration.ofSeconds(30), clock);
    admitted(admission.tryAdmit(WORKER_A));

    clock.advance(Duration.ofSeconds(29));

    assertThat(admission.tryAdmit(WORKER_B))
        .isInstanceOf(SegmentUploadAdmission.FleetLimitReached.class);
  }

  @Test
  @DisplayName("Should not double-release capacity when a reclaimed ticket is later closed")
  void shouldNotDoubleReleaseCapacityWhenAReclaimedTicketIsLaterClosed() {
    var clock = new MutableClock();
    var admission = new SegmentUploadAdmission(1, 100, 8, Duration.ofSeconds(30), clock);
    var abandoned = admitted(admission.tryAdmit(WORKER_A));
    clock.advance(Duration.ofSeconds(31));
    var successor = admitted(admission.tryAdmit(WORKER_B));

    // The wedged stream finally errors out and closes its already-reclaimed ticket.
    abandoned.close();

    assertThat(admission.tryAdmit(WORKER_A))
        .as("a reclaimed ticket must not hand back capacity a second time")
        .isInstanceOf(SegmentUploadAdmission.FleetLimitReached.class);
    successor.close();
  }

  @Test
  @DisplayName(
      "Should invoke the reclaim handler immediately when its ticket was already reclaimed")
  void shouldInvokeReclaimHandlerImmediatelyWhenTicketWasAlreadyReclaimed() {
    var clock = new MutableClock();
    var admission = new SegmentUploadAdmission(1, 100, 8, Duration.ofSeconds(30), clock);
    var reclaimedTicket = admitted(admission.tryAdmit(WORKER_A));
    var handlerInvoked = new AtomicBoolean();
    clock.advance(Duration.ofSeconds(31));

    try (var _ = admitted(admission.tryAdmit(WORKER_B))) {
      reclaimedTicket.onReclaimed(() -> handlerInvoked.set(true));

      assertThat(handlerInvoked)
          .as("a late handler must still observe the reclamation that already happened")
          .isTrue();
    }
  }
}
