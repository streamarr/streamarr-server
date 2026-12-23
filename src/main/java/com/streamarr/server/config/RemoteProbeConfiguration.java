package com.streamarr.server.config;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.services.streaming.probe.BitrateScanner;
import com.streamarr.server.services.streaming.probe.FfprobeService;
import com.streamarr.server.services.streaming.probe.KeyframePacketScanner;
import com.streamarr.server.services.streaming.probe.ProbeCapacitySource;
import com.streamarr.server.services.streaming.probe.ProbeWorkers;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import java.nio.file.Path;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RemoteTranscodeProperties.class)
public class RemoteProbeConfiguration {

  @Bean
  public FfprobeService ffprobeService(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    return remoteFfprobeService(workerSessions, properties);
  }

  // A method reference, so the bean is only a KeyframePacketScanner: Spring matches a singleton by
  // its instance type, and the RemoteFfprobeService itself would be a second FfprobeService bean.
  @Bean
  public KeyframePacketScanner keyframePacketScanner(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    return remoteFfprobeService(workerSessions, properties)::scanKeyframePackets;
  }

  // Only a BitrateScanner, for the same reason as the KeyframePacketScanner bean.
  @Bean
  public BitrateScanner bitrateScanner(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    var service = remoteFfprobeService(workerSessions, properties);
    return new BitrateScanner() {
      @Override
      public BitrateScanChunkOutcome scanChunk(BitrateScanChunkRequest request) {
        return service.scanBitrateScanChunk(request);
      }

      @Override
      public int measuredKeyframeIntervalLimit() {
        return workerSessions.measuredKeyframeIntervalLimit();
      }
    };
  }

  @Bean
  public ProbeWorkers probeWorkers(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    return remoteFfprobeService(workerSessions, properties)::hasCompatibleWorker;
  }

  /** The probe capacity of the connected workers that run the server's current probe version. */
  @Bean
  public ProbeCapacitySource probeCapacitySource(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    var sourceNamespaceId = properties.sourceNamespaceId();
    return () -> workerSessions.probeCapacity(sourceNamespaceId, ProbeVersion.CURRENT);
  }

  private static RemoteFfprobeService remoteFfprobeService(
      WorkerSessions workerSessions, RemoteTranscodeProperties properties) {
    return new RemoteFfprobeService(
        workerSessions, properties.sourceNamespaceId(), Path.of(properties.sourceRoot()));
  }
}
