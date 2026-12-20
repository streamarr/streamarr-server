package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.streamarr.server.properties.SchedulerPollingProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** The db-scheduler settings of each scheduler but the probe scheduler. */
final class SharedSchedulerSettings {

  private SharedSchedulerSettings() {}

  /**
   * Returns new settings that the starter would read, bound even when the starter is off, with the
   * shared polling interval in place of the probe scheduler's.
   */
  static DbSchedulerProperties bind(
      Environment environment, SchedulerPollingProperties pollingProperties) {
    var properties =
        Binder.get(environment)
            .bind("db-scheduler", Bindable.of(DbSchedulerProperties.class))
            .orElseGet(DbSchedulerProperties::new);
    properties.setPollingInterval(pollingProperties.pollingInterval());
    return properties;
  }
}
