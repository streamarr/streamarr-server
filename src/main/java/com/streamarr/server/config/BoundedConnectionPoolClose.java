package com.streamarr.server.config;

import com.streamarr.server.services.audit.SystemWork;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;

/**
 * Closes the connection pool before Spring does and interrupts the close after one second: the
 * pool's own close waits up to its login timeout and more for a database that does not answer. The
 * threads that the cut-off close leaves end with the process.
 */
@Slf4j
public final class BoundedConnectionPoolClose implements DestructionAwareBeanPostProcessor {

  private static final Duration CLOSE_BOUND = Duration.ofSeconds(1);

  @Override
  public void postProcessBeforeDestruction(Object bean, String beanName) {
    if (bean instanceof HikariDataSource pool) {
      closeWithinTheBound(pool);
    }
  }

  @Override
  public boolean requiresDestruction(Object bean) {
    return bean instanceof HikariDataSource;
  }

  private static void closeWithinTheBound(HikariDataSource pool) {
    var closing =
        SystemWork.newThreadFactoryRunningAsSystemActor("connection-pool-close-")
            .newThread(pool::close);
    closing.start();
    try {
      if (closing.join(CLOSE_BOUND)) {
        return;
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }

    log.warn("The connection pool did not close within {}; the shutdown goes on", CLOSE_BOUND);
    closing.interrupt();
  }
}
