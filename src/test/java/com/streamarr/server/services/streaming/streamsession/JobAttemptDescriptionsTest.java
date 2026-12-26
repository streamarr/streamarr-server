package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.withActiveVariantHandles;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.JobAttemptDescriber;
import com.streamarr.server.domain.streaming.JobAttemptDescription;
import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Job Attempt Descriptions Tests")
class JobAttemptDescriptionsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final InMemoryStreamSessionRegistry streamSessions = new InMemoryStreamSessionRegistry();
  private final DescribedWorker worker = new DescribedWorker();
  private final AtomicReference<VariantSwitchState> selected = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextRead = new AtomicReference<>();
  private final JobAttemptDescriptions descriptions =
      JobAttemptDescriptions.builder()
          .jobAttemptControl(worker)
          .runtimeRegistry(streamSessions)
          .clock(new MutableClock())
          .selection(_ -> readSelection())
          .build();

  @Test
  @DisplayName(
      "Should describe the variant as needed last when the player returns to it while the server"
          + " describes it as left")
  void shouldDescribeTheVariantAsNeededLastWhenThePlayerReturnsWhileItIsDescribedAsLeft()
      throws Exception {
    var session = withActiveVariantHandles(defaultLadderSessionBuilder().build());
    streamSessions.register(session);
    var registration = session.getRegistration();
    var playing480p = playing(requestOf(registration, "480p", 1));
    selected.set(playing480p);
    descriptions.tellWorkers(registration);
    selected.set(playing480p.requested(requestOf(registration, "1080p", 2)));
    var back = new AtomicReference<BoundedTask<Void>>();
    worker.beforeNextDescription(() ->
        afterNextRead.set(() -> {
          selected.set(playing480p.requested(requestOf(registration, "480p", 3)));
          back.set(tellingWorkers(registration));
        }));

    descriptions.tellWorkers(registration);
    back.get().await(BOUND);

    assertThat(worker.purposesOf(session.getVariantHandle("480p").orElseThrow()))
        .startsWith(JobAttemptPurpose.NEEDED_VARIANT, JobAttemptPurpose.LEFT_VARIANT)
        .endsWith(JobAttemptPurpose.NEEDED_VARIANT);
  }

  private Optional<VariantSwitchState> readSelection() {
    var read = selected.get();
    Optional.ofNullable(afterNextRead.getAndSet(null)).ifPresent(Runnable::run);
    return Optional.of(read);
  }

  /** Another thread that tells the workers, once it has finished or waits for its turn. */
  private BoundedTask<Void> tellingWorkers(StreamSessionRegistration registration) {
    var telling = BoundedTask.start(() -> descriptions.tellWorkers(registration));
    await().atMost(BOUND).until(() -> telling.isDone() || telling.isBlockedOnAMonitor());
    return telling;
  }

  private static VariantSwitchState playing(SegmentRequest first) {
    return VariantSwitchState.firstRequest(first).delivered(first).orElseThrow();
  }

  private static SegmentRequest requestOf(
      StreamSessionRegistration registration, String variantLabel, long arrival) {
    return SegmentRequest.builder()
        .registration(registration)
        .variantLabel(variantLabel)
        .segmentName(variantLabel + "/segment1.m4s")
        .arrival(arrival)
        .build();
  }

  /** Keeps the descriptions in the order in which the worker gets them. */
  private static final class DescribedWorker extends FakeTranscodeExecutor {

    private record Received(UUID jobAttemptId, JobAttemptDescription description) {}

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final AtomicReference<Runnable> beforeNextDescription = new AtomicReference<>();

    private void beforeNextDescription(Runnable callback) {
      beforeNextDescription.set(callback);
    }

    private List<JobAttemptPurpose> purposesOf(TranscodeHandle handle) {
      return received.stream()
          .filter(each -> each.jobAttemptId().equals(handle.attemptId()))
          .map(each -> each.description().purpose())
          .toList();
    }

    @Override
    public void describe(UUID jobAttemptId, JobAttemptDescriber describer) {
      Optional.ofNullable(beforeNextDescription.getAndSet(null)).ifPresent(Runnable::run);
      describer
          .describe(jobAttemptId)
          .ifPresent(description -> received.add(new Received(jobAttemptId, description)));
    }
  }
}
