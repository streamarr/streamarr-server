package com.streamarr.server.fixtures;

import com.streamarr.server.config.StreamingConfig;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.concurrency.NanoClock;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.delivery.AnsweredWithoutSegmentMetrics;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.PassedOverAudioSegments;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.SeekPriority;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import lombok.Builder;
import org.springframework.context.ApplicationEventPublisher;

public final class StreamingRigFixture {

  private StreamingRigFixture() {}

  @Builder(builderMethodName = "streamingRigBuilder")
  public static StreamingRig streamingRig(
      TranscodeExecutor transcodeExecutor,
      SegmentStore segmentStore,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      Clock clock,
      Clock seekPriorityClock,
      NanoClock nanoClock,
      HeldSegmentRequests heldRequests,
      MutexFactory<StreamSessionRegistration> sessionMutex,
      ApplicationEventPublisher eventPublisher,
      MeterRegistry meterRegistry) {
    var meters = meterRegistry == null ? new SimpleMeterRegistry() : meterRegistry;
    var unservedSegments = UnservedSegmentsFixture.unservedSegmentsCountingInto(meters);
    var held = heldRequests == null ? new HeldSegmentRequests(meters) : heldRequests;
    var seekPriority =
        seekPriorityClock == null
            ? new StreamingConfig()
                .seekPriority(transcodeExecutor, properties, runtimeRegistry, held, meters)
            : SeekPriority.builder()
                .transcodeExecutor(transcodeExecutor)
                .runtimeRegistry(runtimeRegistry)
                .properties(properties)
                .heldRequests(held)
                .meterRegistry(meters)
                .clock(seekPriorityClock)
                .build();
    var lifecycle =
        ProducerLifecycleService.builder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .eventPublisher(eventPublisher == null ? new CapturingEventPublisher() : eventPublisher)
            .sessionMutex(sessionMutex == null ? new MutexFactory<>() : sessionMutex)
            .clock(clock == null ? Clock.systemUTC() : clock)
            .seekPriority(seekPriority)
            .unservedSegments(unservedSegments)
            .build();
    var passedOverAudioSegments = new PassedOverAudioSegments(runtimeRegistry);
    var coordinator =
        SegmentDeliveryCoordinator.builder()
            .segmentStore(segmentStore)
            .producerLifecycle(lifecycle)
            .heldRequests(held)
            .eventPublisher(eventPublisher == null ? new CapturingEventPublisher() : eventPublisher)
            .unservedSegments(unservedSegments)
            .runtimeRegistry(runtimeRegistry)
            .answeredWithoutSegment(new AnsweredWithoutSegmentMetrics(meters))
            .passedOverAudioSegments(passedOverAudioSegments)
            .nanoClock(nanoClock == null ? System::nanoTime : nanoClock)
            .build();
    return StreamingRig.builder()
        .lifecycle(lifecycle)
        .coordinator(coordinator)
        .unservedSegments(unservedSegments)
        .mediaSegmentPublications(new MediaSegmentPublicationListener(seekPriority))
        .passedOverAudioSegments(passedOverAudioSegments)
        .seekPriority(seekPriority)
        .build();
  }

  /**
   * The lifecycle and the coordinator of one server. A streaming service built on the rig takes the
   * rig's unserved segments, so that it and the coordinator follow the same stream sessions.
   */
  @Builder
  public record StreamingRig(
      ProducerLifecycleService lifecycle,
      SegmentDeliveryCoordinator coordinator,
      UnservedSegments unservedSegments,
      MediaSegmentPublicationListener mediaSegmentPublications,
      PassedOverAudioSegments passedOverAudioSegments,
      SeekPriority seekPriority) {}
}
