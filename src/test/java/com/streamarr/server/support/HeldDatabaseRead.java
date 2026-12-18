package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

/**
 * A database read that the database never answers. The read ends at its thread's interrupt, as the
 * connection pool ends an interrupted wait for a connection: it sets the interrupt flag again and
 * fails with the interrupt as the cause.
 */
public final class HeldDatabaseRead {

  private static final Duration HOLD_BOUND = Duration.ofSeconds(30);

  private final CountDownLatch held = new CountDownLatch(1);

  /** Holds the caller until its interrupt, then returns the failure that ends the read. */
  public RuntimeException failureAtTheInterrupt() {
    held.countDown();
    try {
      // Nothing counts this latch down, so only an interrupt ends the wait before its bound.
      new CountDownLatch(1).await(HOLD_BOUND.toSeconds(), TimeUnit.SECONDS);
      return new IllegalStateException("No interrupt ended the held read");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new CannotGetJdbcConnectionException(
          "Failed to obtain JDBC Connection",
          new SQLException("Interrupted during connection acquisition", interrupted));
    }
  }

  public void awaitHeld(Duration bound) throws InterruptedException {
    assertThat(held.await(bound.toMillis(), TimeUnit.MILLISECONDS))
        .as("A read waits for the database")
        .isTrue();
  }
}
