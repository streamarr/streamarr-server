package com.streamarr.server.fakes;

import static com.streamarr.server.fixtures.PaginationFixture.firstSeek;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.auth.HouseholdShareFilter;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.ShareStatusFilter;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fake Profile Household Share Repository Tests")
class FakeProfileHouseholdShareRepositoryTest {

  private static final UUID LOW = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID HIGH = UUID.fromString("80000000-0000-0000-0000-000000000001");
  private static final Instant CREATED_ON = Instant.parse("2026-08-21T12:00:00Z");
  private static final ListOrder OLDEST_FIRST =
      ListOrder.builder().valueKind(SortValueKind.INSTANT).direction(SortDirection.ASC).build();

  private final FakeProfileHouseholdShareRepository fake =
      new FakeProfileHouseholdShareRepository();

  // Java UUID.compareTo uses signed halves. PostgreSQL compares UUIDs byte by byte, so these
  // values must sort LOW before HIGH.
  @Test
  @DisplayName(
      "Should order tied share requests by PostgreSQL uuid byte order when ids straddle the signed"
          + " boundary")
  void shouldOrderTiedShareRequestsByPostgresUuidByteOrderWhenIdsStraddleSignedBoundary() {
    var householdId = UUID.randomUUID();
    for (var id : List.of(HIGH, LOW)) {
      var share =
          ProfileHouseholdShare.builder()
              .profileId(UUID.randomUUID())
              .householdId(householdId)
              .status(ProfileShareStatus.PENDING)
              .build();
      share.setId(id);
      AuditFieldSetter.setCreatedOn(fake.save(share), CREATED_ON);
    }

    var rows =
        fake.rowsIntoHousehold(
            new HouseholdShareFilter(
                householdId,
                new ShareStatusFilter(Set.of(ProfileShareStatus.PENDING), Instant.now()),
                false),
            firstSeek(OLDEST_FIRST, 10));

    assertThat(rows).extracting(row -> row.item().getId()).containsExactly(LOW, HIGH);
  }

  @Test
  @DisplayName("Should preserve expiry when invalidating share requests from a former manager")
  void shouldPreserveExpiryWhenInvalidatingShareRequestsFromFormerManager() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var profileId = UUID.randomUUID();
    var requesterAccountId = UUID.randomUUID();
    var expiredShareRequest =
        fake.save(
            ProfileHouseholdShare.builder()
                .profileId(profileId)
                .householdId(UUID.randomUUID())
                .status(ProfileShareStatus.PENDING)
                .requestedByAccountId(requesterAccountId)
                .expiresAt(now.minusSeconds(1))
                .build());

    fake.invalidatePendingByProfileIdAndRequesterAccountId(
        profileId, requesterAccountId, "requester left", now);

    assertThat(expiredShareRequest)
        .satisfies(shareRequest -> {
          assertThat(shareRequest.getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
          assertThat(shareRequest.getDecidedAt()).isEqualTo(now);
          assertThat(shareRequest.getLastModifiedOn()).isEqualTo(now);
          assertThat(shareRequest.getInvalidationReason()).isEmpty();
        });
  }

  @Test
  @DisplayName("Should leave a share request as stored when invalidating it after its time ran out")
  void shouldLeaveShareRequestAsStoredWhenInvalidatingItAfterItsTimeRanOut() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var expiredShareRequest =
        fake.save(
            ProfileHouseholdShare.builder()
                .profileId(UUID.randomUUID())
                .householdId(UUID.randomUUID())
                .status(ProfileShareStatus.PENDING)
                .requestedByAccountId(UUID.randomUUID())
                .expiresAt(now)
                .build());

    var invalidated = fake.tryInvalidatePending(expiredShareRequest.getId(), "requester left", now);

    assertThat(invalidated).isEmpty();
    assertThat(expiredShareRequest.getStatus()).isEqualTo(ProfileShareStatus.PENDING);
    assertThat(expiredShareRequest.getInvalidationReason()).isEmpty();
  }
}
