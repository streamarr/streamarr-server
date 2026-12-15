package com.streamarr.server.config;

import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import java.nio.file.Path;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RemoteTranscodeProperties.class)
public class RemoteTranscodeConfiguration {

  @Bean
  public TranscodeExecutor remoteTranscodeExecutor(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    return new RemoteTranscodeExecutor(
        workerSessions, properties.sourceNamespaceId(), Path.of(properties.sourceRoot()));
  }
}
