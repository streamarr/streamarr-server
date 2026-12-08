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

  // Eviction reaches only the connections the pool holds. A connection that Hikari was still
  // opening, for a borrower that another connection has since served, joins the pool after the
  // eviction and stays until Hikari's idle timeout. Hikari opens connections one at a time in
  // request order, so a borrow after the eviction gets that connection or one opened after it.
  // Allowing one connection beyond those still in use keeps Hikari from opening another behind it.
  @Override
  public void onApplicationEvent(ContextPausedEvent event) {
    var config = pool.getHikariConfigMXBean();
    var connections = pool.getHikariPoolMXBean();
    var maximumPoolSize = config.getMaximumPoolSize();
    connections.softEvictConnections();
    config.setMaximumPoolSize(Math.min(maximumPoolSize, connections.getActiveConnections() + 1));
    try (var _ = pool.getConnection()) {
      connections.softEvictConnections();
    } catch (SQLException failure) {
      throw new CannotGetJdbcConnectionException(
          "Could not close the paused context's pooled connections", failure);
    } finally {
      config.setMaximumPoolSize(maximumPoolSize);
    }
  }
}
