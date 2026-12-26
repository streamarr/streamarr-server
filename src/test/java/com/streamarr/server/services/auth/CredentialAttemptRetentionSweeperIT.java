package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.repositories.auth.CredentialAttemptRepository;
import com.streamarr.server.support.PostgresLockTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("IntegrationTest")
@DisplayName("Credential attempt retention sweep on several server instances")
class CredentialAttemptRetentionSweeperIT extends AbstractIntegrationTest {

  private static final String IP_ADDRESS = "192.0.2.41";
  private static final Duration RETENTION = Duration.ofDays(30);

  // The context's own scheduled sweep can run during this test. On its clock, the attempts that are
  // expired here are only two and three days old, so it keeps them.
  private static final Instant NOW =
      Instant.now().plus(RETENTION).minus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS);

  @Autowired private CredentialAttemptRepository repository;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  // An expired attempt that another test left behind could hold up one sweep before it reaches the
  // locked row.
  @BeforeEach
  void deleteAttemptsOfEarlierTests() {
    repository.deleteAttemptedBefore(NOW.minus(RETENTION));
    deleteAttempts();
  }

  @AfterEach
  void deleteAttempts() {
    jdbcTemplate.update("DELETE FROM credential_attempt WHERE host(ip_address) = ?", IP_ADDRESS);
  }

  @Test
  @DisplayName(
      "Should delete every expired attempt and fail neither sweep when two server instances sweep"
          + " at once")
  void shouldDeleteEveryExpiredAttemptAndFailNeitherSweepWhenTwoServerInstancesSweepAtOnce()
      throws Exception {
    var held = attemptedAt(NOW.minus(RETENTION).minus(Duration.ofDays(1)));
    attemptedAt(NOW.minus(RETENTION).minus(Duration.ofDays(2)));
    var kept = attemptedAt(NOW.minus(RETENTION).plus(Duration.ofDays(1)));

    try (var instances = Executors.newVirtualThreadPerTaskExecutor();
        var heldRow =
            PostgresLockTestSupport.lockRow(
                RowLockTarget.builder()
                    .dataSource(dataSource)
                    .table("credential_attempt")
                    .rowId(held)
                    .build())) {
      var first = instances.submit(serverInstanceSweeper()::deleteExpiredAttempts);
      var second = instances.submit(serverInstanceSweeper()::deleteExpiredAttempts);
      PostgresLockTestSupport.awaitWaitersBehind(jdbcTemplate, heldRow.backendPid(), 2);
      heldRow.release();

      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM credential_attempt WHERE host(ip_address) = ?",
                UUID.class,
                IP_ADDRESS))
        .containsExactly(kept);
  }

  private CredentialAttemptRetentionSweeper serverInstanceSweeper() {
    return new CredentialAttemptRetentionSweeper(repository, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private UUID attemptedAt(Instant attemptedAt) {
    var id = UUID.randomUUID();
    jdbcTemplate.update(
        "INSERT INTO credential_attempt (id, credential_kind, ip_address, attempted_at)"
            + " VALUES (?, 'ACCOUNT_LOGIN', ?::inet, ?)",
        id,
        IP_ADDRESS,
        OffsetDateTime.ofInstant(attemptedAt, ZoneOffset.UTC));
    return id;
  }
}
