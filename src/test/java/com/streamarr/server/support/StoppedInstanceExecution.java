package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListener.SchedulerEventType;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A scheduled execution that a stopped server instance left picked. Every scheduler sends a
 * heartbeat every 15 seconds, and another instance runs the execution again after four missed ones.
 */
@Builder
public record StoppedInstanceExecution(
    @NonNull String table, @NonNull TaskInstanceId instance, @NonNull Duration lastHeartbeatAgo) {

  // Past four missed heartbeats (60 s) but short of five (75 s), so a limit of five keeps it
  // picked.
  public static final Duration MORE_THAN_FOUR_MISSED_HEARTBEATS = Duration.ofSeconds(67);
  public static final Duration FEWER_THAN_FOUR_MISSED_HEARTBEATS = Duration.ofSeconds(45);

  private static final String STOPPED_INSTANCE = "stopped-server-instance";

  /** Marks the scheduled execution picked by the stopped instance. */
  public void leave(JdbcTemplate jdbcTemplate) {
    var lastHeartbeat =
        OffsetDateTime.ofInstant(Instant.now().minus(lastHeartbeatAgo), ZoneOffset.UTC);
    var picked =
        jdbcTemplate.update(
            "UPDATE "
                + table
                + " SET picked = true, picked_by = ?, version = version + 1, last_heartbeat = ?"
                + " WHERE task_name = ? AND task_instance = ?",
            STOPPED_INSTANCE,
            lastHeartbeat,
            instance.getTaskName(),
            instance.getId());
    assertThat(picked).as("%s is scheduled in %s", instance, table).isOne();
  }

  public boolean stillPicked(JdbcTemplate jdbcTemplate) {
    var picked =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM "
                + table
                + " WHERE task_name = ? AND task_instance = ? AND picked AND picked_by = ?",
            Integer.class,
            instance.getTaskName(),
            instance.getId(),
            STOPPED_INSTANCE);
    return picked != null && picked == 1;
  }

  /** Completes {@code checked} once a scheduler has looked for executions of stopped instances. */
  public static AbstractSchedulerListener completingWhenStoppedInstancesAreChecked(
      CompletableFuture<Void> checked) {
    return new AbstractSchedulerListener() {
      @Override
      public void onSchedulerEvent(SchedulerEventType type) {
        if (type == SchedulerEventType.RAN_DETECT_DEAD) {
          checked.complete(null);
        }
      }
    };
  }
}
