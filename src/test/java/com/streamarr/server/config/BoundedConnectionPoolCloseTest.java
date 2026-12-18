package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.streamarr.server.support.BoundedTask;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@Tag("UnitTest")
@DisplayName("Bounded connection pool close tests")
class BoundedConnectionPoolCloseTest {

  // The pool's own close waits its 30 s login timeout for a connection that it is opening.
  private static final Duration CLOSE_WAIT = Duration.ofSeconds(5);
  private static final Duration CONTEXT_CLOSE_BOUND = Duration.ofSeconds(2);

  private final BoundedConnectionPoolClose boundedClose = new BoundedConnectionPoolClose();
  // The pool closes its metrics tracker as the last step of its close.
  private final CountDownLatch poolCloseEnded = new CountDownLatch(1);
  // A database that accepts the pool's one connection and never answers the login.
  private ServerSocket silentDatabase;

  @BeforeEach
  void setUp() throws IOException {
    silentDatabase = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    silentDatabase.setSoTimeout((int) CLOSE_WAIT.toMillis());
  }

  @AfterEach
  void tearDown() throws IOException {
    silentDatabase.close();
  }

  // The context's close goes on, and the interrupt stays for whoever stops the server.
  @Test
  @DisplayName(
      "Should stop waiting for the pool's close, end that close and keep the interrupt, when the"
          + " thread that closes the context is interrupted")
  void shouldStopWaitingEndTheCloseAndKeepTheInterruptWhenTheClosingThreadIsInterrupted()
      throws Exception {
    var pool = poolOfTheSilentDatabase();

    try (var _ = silentDatabase.accept();
        var closing =
            BoundedTask.start(
                () -> {
                  Thread.currentThread().interrupt();
                  boundedClose.postProcessBeforeDestruction(pool, "dataSource");
                  return Thread.currentThread().isInterrupted();
                })) {
      assertThat(closing.await(CLOSE_WAIT)).as("The close keeps the interrupt").isTrue();
      assertThat(poolCloseEnded.await(CLOSE_WAIT.toSeconds(), TimeUnit.SECONDS))
          .as("The pool's own close ends at its interrupt")
          .isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should close the context within two seconds when the shutdown configuration closes a pool"
          + " whose database does not answer")
  void shouldCloseTheContextWithinTwoSecondsWhenThePoolsDatabaseDoesNotAnswer() {
    new ApplicationContextRunner()
        .withUserConfiguration(ShutdownConfiguration.class)
        .withBean(HikariDataSource.class, this::poolOfTheSilentDatabase)
        .run(
            context -> {
              try (var _ = silentDatabase.accept()) {
                BoundedTask.runWithin(CONTEXT_CLOSE_BOUND, context::close);

                assertThat(poolCloseEnded.await(CLOSE_WAIT.toSeconds(), TimeUnit.SECONDS))
                    .as("The pool's own close ends at its interrupt, not after its login timeout")
                    .isTrue();
              }
            });
  }

  @Test
  @DisplayName("Should leave a bean alone when it is not a connection pool")
  void shouldLeaveABeanAloneWhenItIsNotAConnectionPool() {
    var notAPool = new Object();

    assertThat(boundedClose.requiresDestruction(notAPool)).isFalse();
    assertThatNoException()
        .isThrownBy(() -> boundedClose.postProcessBeforeDestruction(notAPool, "notAPool"));
  }

  private HikariDataSource poolOfTheSilentDatabase() {
    var configuration = new HikariConfig();
    configuration.setJdbcUrl(
        "jdbc:postgresql://127.0.0.1:" + silentDatabase.getLocalPort() + "/streamarr");
    configuration.setUsername("streamarr");
    configuration.setPassword("streamarr");
    configuration.setMinimumIdle(1);
    // The pool starts without a connection and opens one in the background.
    configuration.setInitializationFailTimeout(-1);
    configuration.setMetricsTrackerFactory((_, _) -> new PoolCloseSignal(poolCloseEnded));
    return new HikariDataSource(configuration);
  }

  // Every method of the tracker has a default, so it cannot be a lambda.
  private record PoolCloseSignal(CountDownLatch poolCloseEnded) implements IMetricsTracker {
    @Override
    public void close() {
      poolCloseEnded.countDown();
    }
  }
}
