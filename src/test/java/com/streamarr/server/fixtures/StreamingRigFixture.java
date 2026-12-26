package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.concurrency.NanoClock;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.delivery.AnsweredWithoutSegmentMetrics;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.PassedOverAudioSegments;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.ViewerStatusListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import lombok.Builder;
import org.springframework.context.ApplicationEventPublisher;

public final class StreamingRigFixture {

  private StreamingRigFixture() {}

  @Builder(builderMethodName = "streamingRigBuilder")
  public static StreamingRig streamingRig(
      ConnectedWorkers connectedWorkers,
      JobAttemptControl jobAttemptControl,
      SegmentStore segmentStore,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry,
      Clock clock,
      NanoClock nanoClock,
      HeldSegmentRequests heldRequests,
      MutexFactory<StreamSessionRegistration> sessionMutex,
      ApplicationEventPublisher eventPublisher,
      MeterRegistry meterRegistry) {
    var meters = meterRegistry == null ? new SimpleMeterRegistry() : meterRegistry;
    var unservedSegments = UnservedSegmentsFixture.unservedSegmentsCountingInto(meters);
    var held = heldRequests == null ? new HeldSegmentRequests(meters) : heldRequests;
    var lifecycle =
        ProducerLifecycleService.builder()
            .connectedWorkers(connectedWorkers)
            .jobAttemptControl(jobAttemptControl)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .eventPublisher(eventPublisher == null ? new CapturingEventPublisher() : eventPublisher)
            .sessionMutex(sessionMutex == null ? new MutexFactory<>() : sessionMutex)
            .clock(clock == null ? Clock.systemUTC() : clock)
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
        .mediaSegmentPublications(new MediaSegmentPublicationListener(runtimeRegistry))
        .jobAttemptProgress(new JobAttemptProgressListener(lifecycle))
        .passedOverAudioSegments(passedOverAudioSegments)
        .viewerStatusListener(new ViewerStatusListener(lifecycle, Runnable::run))
        .build();
  }

  public static class StreamingRigBuilder {

    /** One executor that serves both interfaces, as the server's does. */
    public <E extends ConnectedWorkers & JobAttemptControl> StreamingRigBuilder transcodeExecutor(
        E transcodeExecutor) {
      return connectedWorkers(transcodeExecutor).jobAttemptControl(transcodeExecutor);
    }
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
      JobAttemptProgressListener jobAttemptProgress,
      PassedOverAudioSegments passedOverAudioSegments,
      ViewerStatusListener viewerStatusListener) {}
}
