package com.streamarr.server.config;

import com.streamarr.server.services.concurrency.Sleeper;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TimeConfiguration {

  @Bean
  public Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  public Sleeper sleeper() {
    return duration -> Thread.sleep(duration.toMillis());
  }
}
