package com.streamarr.server.config;

import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.services.streaming.remote.RemoteSubtitleExtractor;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacitySource;
import com.streamarr.server.services.subtitle.SubtitleExtractor;
import java.nio.file.Path;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RemoteTranscodeProperties.class)
public class RemoteSubtitleExtractionConfiguration {

  @Bean
  public SubtitleExtractor subtitleExtractor(
      WorkerSessionServer workerSessionServer,
      RemoteTranscodeProperties properties,
      SubtitleDocumentStore documentStore) {
    return RemoteSubtitleExtractor.builder()
        .server(workerSessionServer)
        .sourceNamespaceId(properties.sourceNamespaceId())
        .sourceRoot(Path.of(properties.sourceRoot()))
        .documentStore(documentStore)
        .build();
  }

  /** The subtitle extraction capacity of the connected workers that run the current version. */
  @Bean
  public SubtitleExtractionCapacitySource subtitleExtractionCapacitySource(
      WorkerSessionServer workerSessionServer, RemoteTranscodeProperties properties) {
    var sourceNamespaceId = properties.sourceNamespaceId();
    return () ->
        workerSessionServer.subtitleExtractionCapacity(
            sourceNamespaceId, SubtitleExtractionVersion.CURRENT);
  }
}
