package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** An execution in a db-scheduler table, with the columns that a scheduler's claim reads. */
public record ScheduledExecutionRow(
    boolean picked, int consecutiveFailures, Instant executionTime) {

  private static final String SELECT = "SELECT picked, consecutive_failures, execution_time FROM ";
  private static final RowMapper<ScheduledExecutionRow> ROW =
      (row, _) ->
          new ScheduledExecutionRow(
              row.getBoolean("picked"),
              row.getInt("consecutive_failures"),
              row.getTimestamp("execution_time").toInstant());

  /** The one execution in the table. */
  public static ScheduledExecutionRow onlyRowOf(JdbcTemplate jdbcTemplate, String table) {
    return jdbcTemplate.queryForObject(SELECT + table, ROW);
  }

  /** The execution of one task instance in the table. */
  public static ScheduledExecutionRow rowOf(
      JdbcTemplate jdbcTemplate, String table, String taskInstance) {
    return jdbcTemplate.queryForObject(
        SELECT + table + " WHERE task_instance = ?", ROW, taskInstance);
  }

  /** Requires what a release at shutdown leaves: a claim at {@code now} picks the execution. */
  public void assertClaimableWithoutAFailureAt(Instant now) {
    assertThat(picked).as("The execution is picked").isFalse();
    assertThat(consecutiveFailures).as("The execution's failures").isZero();
    assertThat(executionTime).as("The execution's due time").isBeforeOrEqualTo(now);
  }
}
