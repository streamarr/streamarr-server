package com.streamarr.server.config;

import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.properties.WorkerSessionProperties;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.remote.ProbeReportLimits;
import com.streamarr.server.services.streaming.remote.WorkerSessionDirectMemory;
import com.streamarr.server.services.streaming.remote.WorkerSessionKeepalive;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessionServerConfiguration;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@RequiredArgsConstructor
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({WorkerSessionProperties.class, SubtitleExtractionProperties.class})
public class WorkerSessionConfiguration {

  private final ApplicationEventPublisher eventPublisher;

  @Bean
  public WorkerSessionServerConfiguration workerSessionServerConfiguration(
      WorkerSessionProperties properties, SubtitleExtractionProperties subtitleExtraction) {
    return WorkerSessionServerConfiguration.builder()
        .address(properties.address())
        .port(properties.port())
        .probeTimeout(properties.probeTimeout())
        .keyframeScanTimeout(properties.keyframeScanTimeout())
        .bitrateScanChunkTimeout(properties.bitrateScanChunkTimeout())
        .probeCancellationTimeout(properties.probeCancellationTimeout())
        .startReportTimeout(properties.startReportTimeout())
        .keepalive(
            new WorkerSessionKeepalive(
                properties.keepalive().time(), properties.keepalive().timeout()))
        .probeReportLimits(probeReportLimits(properties.probeReport()))
        .subtitleExtractionTimeout(subtitleExtraction.timeout())
        .subtitleReportLimits(
            SubtitleReportLimits.builder()
                .documentLengthLimitBytes(subtitleExtraction.documentLengthLimitBytes())
                .assDocumentLengthLimitBytes(subtitleExtraction.assDocumentLengthLimitBytes())
                .pgsDocumentLengthLimitBytes(subtitleExtraction.pgsDocumentLengthLimitBytes())
                .fontLengthLimitBytes(subtitleExtraction.fontLengthLimitBytes())
                .build())
        .build();
  }

  // The worker sessions close the server when they close.
  @Bean(destroyMethod = "")
  public WorkerSessionServer workerSessionServer(WorkerSessionServerConfiguration configuration) {
    return new WorkerSessionServer(configuration);
  }

  @Bean
  public WorkerSessionDirectMemory workerSessionDirectMemory() {
    return new WorkerSessionDirectMemory();
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  public WorkerSessions workerSessions(
      WorkerSessionServerConfiguration configuration,
      WorkerSessionServer workerSessionServer,
      SegmentStore segmentStore,
      RuntimeStreamSessionRegistry streamSessions,
      MeterRegistry meterRegistry) {
    return WorkerSessions.builder()
        .configuration(configuration)
        .listener(workerSessionServer)
        .segmentStore(segmentStore)
        .stillRegistered(streamSessions::isRegistered)
        .meterRegistry(meterRegistry)
        .eventPublisher(eventPublisher)
        .build();
  }

  private static ProbeReportLimits probeReportLimits(WorkerSessionProperties.ProbeReport report) {
    return ProbeReportLimits.builder()
        .keyframeLimit(report.keyframeLimit())
        .measuredKeyframeIntervalLimit(report.measuredKeyframeIntervalLimit())
        .lengthLimitBytes(report.lengthLimit().toBytes())
        .resultLengthLimitBytes(report.resultLengthLimit().toBytes())
        .idleTimeout(report.idleTimeout())
        .memoryBudgetBytes(report.memoryBudget().toBytes())
        .build();
  }

  @Bean
  public HeldSegmentRequests heldSegmentRequests(WorkerSessions workerSessions) {
    return workerSessions.heldSegmentRequests();
  }
}
