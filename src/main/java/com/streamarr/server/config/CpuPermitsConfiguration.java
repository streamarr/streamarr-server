package com.streamarr.server.config;

import com.streamarr.server.services.concurrency.CpuPermitSizing;
import com.streamarr.server.services.concurrency.CpuPermits;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class CpuPermitsConfiguration {

  /**
   * Sizes the permits with {@link CpuPermitSizing}. Image decoding, resizing, and BlurHash encoding
   * each hold a permit while they run.
   */
  @Bean
  public CpuPermits cpuPermits(@Value("${cpu.permits:0}") int configuredPermits) {
    var sizing =
        CpuPermitSizing.builder()
            .configuredPermits(configuredPermits)
            .availableProcessors(Runtime.getRuntime().availableProcessors())
            .build();

    return new CpuPermits(sizing.count());
  }
}
