package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.TargetedStart;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Step Outliving Its Stream Session Tests")
class StepOutlivingItsStreamSessionTest {

  private final CommandInterruptingExecutor workers = new CommandInterruptingExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final ProducerLifecycleService lifecycle =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(workers)
          .segmentStore(segmentStore)
          .properties(
              StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build())
          .runtimeRegistry(streamSessions)
          .build()
          .lifecycle();

  /** A step that changes a stream session, which ends while the step waits for a worker or disk. */
  enum Step {
    SUSPENDS_THE_VARIANTS {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        test.workers.duringNextStop(test.endOf(session));
        test.lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
        return session;
      }
    },
    RESUMES_A_VARIANT {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        test.lifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
        var request = test.request(session, StreamSession.defaultVariant(), "segment2.m4s");
        test.workers.duringNextStart(test.endOf(session));
        test.lifecycle.recoverResolved(request);
        return session;
      }
    },
    STARTS_A_VARIANT_ON_DEMAND {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultLadderSessionBuilder().build());
        test.workers.duringNextStart(test.endOf(session));
        test.request(session, "1080p", "1080p/init.mp4");
        return session;
      }
    },
    RELOCATES_A_VARIANT {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        var seek = test.request(session, StreamSession.defaultVariant(), "segment40.m4s");
        test.workers.duringNextStart(test.endOf(session));
        test.lifecycle.recoverResolved(seek);
        return session;
      }
    },
    REPLACES_A_JOB_ATTEMPT {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        var request = test.request(session, StreamSession.defaultVariant(), "segment0.m4s");
        test.workers.markDead(session.getStreamSessionId());
        test.workers.duringNextStart(test.endOf(session));
        test.lifecycle.recoverResolved(request);
        return session;
      }
    },
    GIVES_A_VARIANT_UP {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        var request = test.request(session, StreamSession.defaultVariant(), "segment0.m4s");
        test.workers.failTerminally(session.getRegistration(), TranscodeFailure.OUTPUT_MISMATCH);
        test.workers.duringNextStop(test.endOf(session));
        test.lifecycle.recoverResolved(request);
        return session;
      }
    },
    COMPLETES_A_VARIANT_SWITCH {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultLadderSessionBuilder().build());
        var delivered = test.switchFrom480pTo1080p(session);
        test.workers.duringNextStop(test.endOf(session));
        test.lifecycle.completeVariantSwitch(delivered);
        return session;
      }
    },
    STOPS_ITS_LEFT_VARIANT_FOR_THE_REQUESTED_ONE {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        test.workers.limitJobSlots(1);
        var session = test.started(defaultLadderSessionBuilder().build());
        test.lifecycle.completeVariantSwitch(test.request(session, "480p", "480p/segment0.m4s"));
        test.workers.duringNextStop(test.endOf(session));
        test.request(session, "1080p", "1080p/segment1.m4s");
        return session;
      }
    },
    SETTLES_A_SHORT_COPY {
      @Override
      StreamSession outlive(StepOutlivingItsStreamSessionTest test) {
        var session = test.started(defaultSessionBuilder().build());
        test.segmentStore.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
        test.segmentStore.duringNextRead(test.endOf(session));
        test.lifecycle.settleCompletedJobAttempt(
            CompletedJobAttempt.builder()
                .registration(session.getRegistration())
                .jobAttemptId(session.getHandle().orElseThrow().attemptId())
                .variantLabel(StreamSession.defaultVariant())
                .sourceEndedEarly(Optional.empty())
                .build());
        return session;
      }
    };

    abstract StreamSession outlive(StepOutlivingItsStreamSessionTest test);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Step.class)
  @DisplayName(
      "Should leave a stream session ended when a step that began before the end finishes after it")
  void shouldLeaveAStreamSessionEndedWhenAStepThatBeganBeforeTheEndFinishesAfterIt(Step step) {
    var ended = step.outlive(this);

    assertThat(streamSessions.findById(ended.getStreamSessionId())).isEmpty();
  }

  private StreamSession started(StreamSession session) {
    lifecycle.register(session);
    return lifecycle.startListedVariant(session, firstListedVariant(session));
  }

  private Runnable endOf(StreamSession session) {
    return () ->
        assertThat(lifecycle.removeSession(session.getRegistration())).containsSame(session);
  }

  private SegmentRequest request(StreamSession session, String variantLabel, String segmentName) {
    return lifecycle.prepareRequestedVariant(session.getRegistration(), variantLabel, segmentName);
  }

  // The player received a segment of 480p and then asked for 1080p, so 480p is the left variant.
  private SegmentRequest switchFrom480pTo1080p(StreamSession session) {
    lifecycle.completeVariantSwitch(request(session, "480p", "480p/segment0.m4s"));
    var requested = request(session, "1080p", "1080p/segment1.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    return requested;
  }

  /** Runs an action once while a worker takes the next start or stop. */
  private static final class CommandInterruptingExecutor extends FakeTranscodeExecutor {

    private final AtomicReference<Runnable> duringNextStart = new AtomicReference<>(() -> {});
    private final AtomicReference<Runnable> duringNextStop = new AtomicReference<>(() -> {});

    private void duringNextStart(Runnable action) {
      duringNextStart.set(action);
    }

    private void duringNextStop(Runnable action) {
      duringNextStop.set(action);
    }

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      duringNextStart.getAndSet(() -> {}).run();
      return super.start(request);
    }

    @Override
    public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
      duringNextStart.getAndSet(() -> {}).run();
      return super.start(request, target);
    }

    @Override
    public void stop(StreamSessionRegistration registration) {
      duringNextStop.getAndSet(() -> {}).run();
      super.stop(registration);
    }

    @Override
    public synchronized void stopVariant(
        StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
      duringNextStop.getAndSet(() -> {}).run();
      super.stopVariant(registration, variantLabel, attemptId);
    }
  }
}
