package com.streamarr.server.support;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextPausedEvent;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

// Every cached test context owns a pool against the one shared PostgreSQL container, and the
// context cache pauses a context whenever a test switches away from it. Closing the paused
// context's connections keeps the container's connection limit independent of the context count.
public class PausedContextConnectionRelease implements ApplicationListener<ContextPausedEvent> {

  private final HikariDataSource pool;

  // The observability profile's JDBC instrumentation wraps the context's pool.
  public PausedContextConnectionRelease(DataSource dataSource) throws SQLException {
    this.pool = dataSource.unwrap(HikariDataSource.class);
  }

  @Override
  public void onApplicationEvent(ContextPausedEvent event) {
    var connections = pool.getHikariPoolMXBean();
    connections.softEvictConnections();
    closeTheConnectionStillOpening(connections.getActiveConnections() + 1);
  }

  // Eviction misses a connection that Hikari is still opening. Hikari opens one connection at a
  // time, so a borrow allowed just one more connection gets that one, or a new one when none is
  // opening, and nothing opens behind it.
  private void closeTheConnectionStillOpening(int connectionsAllowed) {
    var config = pool.getHikariConfigMXBean();
    var maximumPoolSize = config.getMaximumPoolSize();
    config.setMaximumPoolSize(Math.min(maximumPoolSize, connectionsAllowed));
    try (var _ = pool.getConnection()) {
      pool.getHikariPoolMXBean().softEvictConnections();
    } catch (SQLException failure) {
      throw new CannotGetJdbcConnectionException(
          "Could not close the paused context's pooled connections", failure);
    } finally {
      config.setMaximumPoolSize(maximumPoolSize);
    }
  }
}
