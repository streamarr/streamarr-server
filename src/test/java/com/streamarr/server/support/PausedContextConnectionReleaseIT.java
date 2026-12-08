package com.streamarr.server.support;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.backendState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextPausedEvent;

@Tag("IntegrationTest")
@DisplayName("Paused Context Connection Release Integration Tests")
class PausedContextConnectionReleaseIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final int POOL_SIZE = 2;
  private static final String OPENING_LOCK_KEY =
      "hashtextextended('paused-context-connection-opening', 0)";

  @Autowired private ConfigurableApplicationContext context;
  @Autowired private HikariDataSource dataSource;

  @Test
  @DisplayName("Should hold no database connections when the cached context is paused")
  void shouldHoldNoDatabaseConnectionsWhenTheCachedContextIsPaused() throws SQLException {
    dataSource.getConnection().close();
    var pool = dataSource.getHikariPoolMXBean();
    assertThat(pool.getTotalConnections()).isPositive();

    context.pause();
    try {
      await()
          .during(Duration.ofMillis(500))
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(pool.getTotalConnections()).isZero());
    } finally {
      context.restart();
    }
  }

  @Test
  @DisplayName(
      "Should close the connection that the pool was still opening when the context paused")
  void shouldCloseTheConnectionThatThePoolWasStillOpeningWhenTheContextPaused() throws Exception {
    try (var pool = poolOpeningConnectionsBehindTheLock(dataSource);
        var holder = dataSource.getConnection()) {
      var release = new PausedContextConnectionRelease(pool);
      var lent = pool.getConnection();
      holder.setAutoCommit(false);
      lockConnectionOpenings(holder);
      // The waiter's borrow starts an opening, and returning the lent connection serves the waiter
      // first, so the opening finishes with no borrower waiting for it.
      int openingPid;
      try (var waiter = BoundedTask.start(() -> pool.getConnection().close())) {
        openingPid = awaitBlockedBackendPid(holder, backendPid(holder), "advisory");
        lent.close();
        waiter.await(BOUND);
      }

      // The opening stays parked until the pause has returned or waits for a connection, so it
      // finishes after the pause's first eviction.
      try (var pausing =
          BoundedTask.start(() -> release.onApplicationEvent(new ContextPausedEvent(context)))) {
        await()
            .atMost(BOUND)
            .until(
                () ->
                    pausing.isDone()
                        || pool.getHikariPoolMXBean().getThreadsAwaitingConnection() > 0);
        holder.rollback();
        pausing.await(BOUND);
      }

      // Hikari closes an evicted connection on its own closer thread, so only the database sees
      // when the backend ends.
      await()
          .atMost(BOUND)
          .untilAsserted(
              () ->
                  assertThat(backendState(holder, openingPid))
                      .as("state of the backend whose opening spanned the pause")
                      .isEmpty());
    }
  }

  @ParameterizedTest(name = "{0} of the pool's connections lent")
  @ValueSource(ints = {1, POOL_SIZE})
  @DisplayName(
      "Should close the connections still lent when the context paused once they are returned")
  void shouldCloseTheConnectionsStillLentWhenTheContextPausedOnceTheyAreReturned(int lentCount)
      throws Exception {
    try (var pool = new HikariDataSource(poolConfigLike(dataSource))) {
      var release = new PausedContextConnectionRelease(pool);
      var lent = new ArrayList<Connection>();
      for (var borrowed = 0; borrowed < lentCount; borrowed++) {
        lent.add(pool.getConnection());
      }

      BoundedTask.runWithin(
          BOUND, () -> release.onApplicationEvent(new ContextPausedEvent(context)));
      for (var connection : lent) {
        connection.close();
      }

      assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isZero();
    }
  }

  @Test
  @DisplayName("Should pause without failing when the context's pool is already closed")
  void shouldPauseWithoutFailingWhenTheContextsPoolIsAlreadyClosed() throws SQLException {
    try (var pool = new HikariDataSource(poolConfigLike(dataSource))) {
      var release = new PausedContextConnectionRelease(pool);
      pool.close();

      assertThatNoException()
          .isThrownBy(() -> release.onApplicationEvent(new ContextPausedEvent(context)));
    }
  }

  @Test
  @DisplayName("Should restore the pool's configured maximum size when a pause finds it lowered")
  void shouldRestoreThePoolsConfiguredMaximumSizeWhenAPauseFindsItLowered() throws SQLException {
    try (var pool = new HikariDataSource(poolConfigLike(dataSource))) {
      var release = new PausedContextConnectionRelease(pool);
      pool.getHikariConfigMXBean().setMaximumPoolSize(1);

      release.onApplicationEvent(new ContextPausedEvent(context));

      assertThat(pool.getMaximumPoolSize()).isEqualTo(POOL_SIZE);
    }
  }

  @Test
  @DisplayName("Should refuse a pool that keeps its idle connections alive when built")
  void shouldRefuseAPoolThatKeepsItsIdleConnectionsAliveWhenBuilt() {
    var config = poolConfigLike(dataSource);
    config.setKeepaliveTime(Duration.ofSeconds(30).toMillis());

    try (var pool = new HikariDataSource(config)) {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> new PausedContextConnectionRelease(pool));
    }
  }

  // Opening a connection first waits for the lock that the test holds, which parks the opening at
  // a point the test chooses.
  private static HikariDataSource poolOpeningConnectionsBehindTheLock(HikariDataSource pool) {
    var config = poolConfigLike(pool);
    config.setConnectionInitSql("SELECT pg_advisory_xact_lock_shared(" + OPENING_LOCK_KEY + ")");
    return new HikariDataSource(config);
  }

  // A small pool configured like the context's.
  private static HikariConfig poolConfigLike(HikariDataSource pool) {
    var config = new HikariConfig();
    config.setJdbcUrl(pool.getJdbcUrl());
    config.setUsername(pool.getUsername());
    config.setPassword(pool.getPassword());
    config.setDataSourceProperties(pool.getDataSourceProperties());
    config.setMinimumIdle(pool.getMinimumIdle());
    config.setKeepaliveTime(pool.getKeepaliveTime());
    config.setMaximumPoolSize(POOL_SIZE);
    return config;
  }

  private static void lockConnectionOpenings(Connection holder) throws SQLException {
    try (var statement = holder.createStatement()) {
      statement.execute("SELECT pg_advisory_xact_lock(" + OPENING_LOCK_KEY + ")");
    }
  }
}
