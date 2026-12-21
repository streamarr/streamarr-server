package com.streamarr.server.config;

import com.streamarr.server.services.concurrency.CpuPermitSizing;
import com.streamarr.server.services.concurrency.CpuPermits;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

@Slf4j
@Configuration(proxyBeanMethods = false)
public class CpuPermitsConfiguration {

  /**
   * Sizes the permits with {@link CpuPermitSizing} from the processors and maximum heap that the
   * JVM reports at startup. Image decoding, resizing, and BlurHash encoding hold a permit each.
   */
  @Bean
  public CpuPermits cpuPermits(@Value("${cpu.permits:0}") int configuredPermits) {
    var runtime = Runtime.getRuntime();
    var sizing =
        CpuPermitSizing.builder()
            .configuredPermits(configuredPermits)
            .availableProcessors(runtime.availableProcessors())
            .maxHeap(DataSize.ofBytes(runtime.maxMemory()))
            .build();
    var count = sizing.count();
    log.info(
        "CPU permits: {}, decided by {} (cpu.permits: {}, available processors: {},"
            + " maximum heap: {} MiB, heap per permit by default: {} MiB)",
        count.permits(),
        count.decidedBy(),
        sizing.configuredPermits(),
        sizing.availableProcessors(),
        sizing.maxHeap().toMegabytes(),
        CpuPermitSizing.HEAP_PER_PERMIT.toMegabytes());

    return new CpuPermits(count.permits());
  }
}
