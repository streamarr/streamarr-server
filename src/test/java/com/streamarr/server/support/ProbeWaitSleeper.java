package com.streamarr.server.support;

import com.streamarr.server.services.concurrency.Sleeper;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Parks as the server's sleeper does, and counts down a test's latch at each sleep of a scan's
 * probe wait. The wait first sleeps once it has read its probes and looked up the operation's stop.
 */
public final class ProbeWaitSleeper implements Sleeper {

  // FileDiscoveryRuns names the threads on which a scan waits for its probes.
  private static final String PROBE_WAIT_THREADS = "library-scan-probes-";

  private final Sleeper parking = Sleeper.parking();
  private final AtomicReference<CountDownLatch> probeWaitSleeps =
      new AtomicReference<>(new CountDownLatch(0));

  /** Returns a latch that the next {@code count} sleeps of a scan's probe wait count down. */
  public CountDownLatch nextProbeWaitSleeps(int count) {
    var sleeps = new CountDownLatch(count);
    probeWaitSleeps.set(sleeps);
    return sleeps;
  }

  @Override
  public void sleep(Duration duration) throws InterruptedException {
    if (Thread.currentThread().getName().startsWith(PROBE_WAIT_THREADS)) {
      probeWaitSleeps.get().countDown();
    }

    parking.sleep(duration);
  }

  /** Gives the server a {@link ProbeWaitSleeper} in place of its own sleeper. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class Configuration {

    @Bean
    @Primary
    ProbeWaitSleeper probeWaitSleeper() {
      return new ProbeWaitSleeper();
    }
  }
}
